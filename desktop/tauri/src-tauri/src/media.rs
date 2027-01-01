use souvlaki::{
    MediaControlEvent, MediaControls, MediaMetadata, MediaPlayback, MediaPosition, PlatformConfig,
};
use std::{cell::RefCell, time::Duration};
use tauri::{Manager, WebviewWindow, Wry, async_runtime, menu::MenuItem};
use wildstring_desktop_core::{Command, Desktop, Playback};

// The OS session is created, updated and dropped on Tauri's main thread.
thread_local! {
    static CONTROLS: RefCell<Option<MediaControls>> = const { RefCell::new(None) };
}

fn attach(
    window: &WebviewWindow,
    desktop: &Desktop,
) -> Result<MediaControls, Box<dyn std::error::Error>> {
    // souvlaki unwraps a missing session bus inside its MPRIS worker.
    #[cfg(target_os = "linux")]
    dbus::blocking::Connection::new_session()?;
    let mut controls = MediaControls::new(PlatformConfig {
        dbus_name: "wildstring",
        display_name: "撒野 WildString",
        #[cfg(windows)]
        hwnd: Some(window.hwnd()?.0),
        #[cfg(not(windows))]
        hwnd: None,
    })?;
    let commands = desktop.commands();
    let app = window.app_handle().clone();
    controls.attach(move |event| {
        let command = match event {
            MediaControlEvent::Play => Command::Play,
            MediaControlEvent::Pause | MediaControlEvent::Stop => Command::Pause,
            MediaControlEvent::Toggle => Command::PlayPause,
            MediaControlEvent::Previous => Command::Previous,
            MediaControlEvent::Next => Command::Next,
            MediaControlEvent::Raise => return super::show_main(&app),
            MediaControlEvent::Quit => return app.exit(0),
            _ => return,
        };
        let _ = commands.send(command);
    })?;
    Ok(controls)
}

pub fn connect(window: &WebviewWindow, desktop: &Desktop, toggle: Option<MenuItem<Wry>>) {
    match attach(window, desktop) {
        Ok(controls) => CONTROLS.set(Some(controls)),
        Err(error) => eprintln!("系统媒体控件不可用（{error}）"),
    }
    let app = window.app_handle().clone();
    let mut playback = desktop.playback();
    async_runtime::spawn(async move {
        let mut previous = Playback::default();
        playback.mark_changed();
        while playback.changed().await.is_ok() {
            let current = playback.borrow_and_update().clone();
            if current.playing != previous.playing
                && let Some(toggle) = &toggle
            {
                let _ = toggle.set_text(if current.playing { "暂停" } else { "播放" });
            }
            let status = media_status(&current);
            let changed = (metadata(&current) != metadata(&previous)).then(|| current.clone());
            previous = current;
            if app
                .run_on_main_thread(move || publish(changed, status))
                .is_err()
            {
                break;
            }
        }
    });
}

pub fn detach() {
    CONTROLS.take();
}

fn publish(changed: Option<Playback>, status: MediaPlayback) {
    CONTROLS.with_borrow_mut(|slot| {
        let Some(controls) = slot else { return };
        if let Some(track) = changed
            && let Err(error) = controls.set_metadata(metadata(&track))
        {
            eprintln!("无法更新系统媒体信息（{error}）");
        }
        if let Err(error) = controls.set_playback(status) {
            eprintln!("无法更新系统播放状态（{error}）");
        }
    });
}

fn metadata(state: &Playback) -> MediaMetadata<'_> {
    // Empty strings clear the previous track in SMTC. None leaves those fields unchanged.
    MediaMetadata {
        title: Some(&state.title),
        artist: Some(&state.artist),
        album: Some(&state.album),
        duration: state.duration.map(Duration::from_secs_f64),
        cover_url: state.cover.as_ref().map(|cover| cover.url.as_str()),
    }
}

fn media_status(state: &Playback) -> MediaPlayback {
    let progress = state
        .position
        .map(|s| MediaPosition(Duration::from_secs_f64(s)));
    if state.playing {
        MediaPlayback::Playing { progress }
    } else if state.title.is_empty() {
        MediaPlayback::Stopped
    } else {
        MediaPlayback::Paused { progress }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "linux")]
    #[test]
    fn a_playback_error_does_not_discard_the_media_session() {
        let mut controls = MediaControls::new(PlatformConfig {
            dbus_name: "test",
            display_name: "Test",
            hwnd: None,
        })
        .unwrap();
        // An unattached MPRIS session deterministically returns ThreadNotRunning.
        assert!(controls.set_playback(MediaPlayback::Stopped).is_err());
        CONTROLS.set(Some(controls));
        publish(None, MediaPlayback::Stopped);
        assert!(CONTROLS.take().is_some());
    }

    #[test]
    fn pausing_preserves_track_and_progress_but_switching_servers_clears_both() {
        let mut state = Playback {
            title: "山路".into(),
            artist: "测试艺人".into(),
            album: "归途".into(),
            duration: Some(90.0),
            position: Some(12.5),
            playing: true,
            cover: None,
        };
        let progress = Some(MediaPosition(Duration::from_millis(12500)));
        assert_eq!(media_status(&state), MediaPlayback::Playing { progress });
        let playing = state.clone();
        state.playing = false;
        assert_eq!(media_status(&state), MediaPlayback::Paused { progress });
        assert_eq!(metadata(&playing), metadata(&state));
        assert_eq!(metadata(&state).duration, Some(Duration::from_secs(90)));
        state = Playback::default();
        assert_eq!(media_status(&state), MediaPlayback::Stopped);
        let cleared = metadata(&state);
        assert_eq!(
            (cleared.title, cleared.artist, cleared.album),
            (Some(""), Some(""), Some(""))
        );
    }
}
