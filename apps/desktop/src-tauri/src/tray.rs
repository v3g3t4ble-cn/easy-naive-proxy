use crate::{Action, Snapshot};
use std::sync::Mutex;
use tauri::{
    menu::{Menu, MenuItem, PredefinedMenuItem, Submenu},
    tray::{TrayIcon, TrayIconBuilder},
    AppHandle, Manager, Window, WindowEvent, Wry,
};

const ID: &str = "easy-naive";
const SHOW: &str = "tray:show";
const DISCONNECT: &str = "tray:disconnect";
const QUIT: &str = "tray:quit";
const NODE: &str = "tray:node:";

#[derive(PartialEq, Eq)]
struct View {
    nodes: Vec<(String, String)>,
    active: Option<String>,
    ready: bool,
    failed: bool,
}

impl From<&Snapshot> for View {
    fn from(snapshot: &Snapshot) -> Self {
        let status = &snapshot.status;
        Self {
            nodes: snapshot
                .nodes
                .iter()
                .map(|n| (n.id.clone(), n.name.clone()))
                .collect(),
            active: status.active_id.clone(),
            ready: status.core_version.is_some(),
            failed: status.active_id.is_some() && status.latency_ms.is_none(),
        }
    }
}

impl View {
    fn label(&self) -> String {
        if !self.ready {
            return "内核不可用".into();
        }
        let Some(id) = &self.active else {
            return "未连接".into();
        };
        let state = if self.failed {
            "检测失败"
        } else {
            "已连接"
        };
        self.nodes
            .iter()
            .find(|n| &n.0 == id)
            .map(|(_, name)| format!("{state} · {name}"))
            .unwrap_or_else(|| state.into())
    }
}

struct Tray {
    icon: TrayIcon,
    status: MenuItem<Wry>,
    nodes: Submenu<Wry>,
    disconnect: MenuItem<Wry>,
    last: Option<View>,
}

impl Tray {
    fn busy(&mut self, label: &str) -> tauri::Result<()> {
        self.last = None;
        self.nodes.set_enabled(false)?;
        self.disconnect.set_enabled(false)?;
        self.status.set_text(label)?;
        self.icon
            .set_tooltip(Some(format!("Easy Naive Proxy · {label}")))
    }

    fn update(&mut self, view: View) -> tauri::Result<()> {
        if self.last.as_ref() == Some(&view) {
            return Ok(());
        }
        let app = self.icon.app_handle();
        let label = view.label();
        self.status.set_text(label.replace('&', "&&"))?;
        self.icon
            .set_tooltip(Some(format!("Easy Naive Proxy · {label}")))?;
        self.disconnect.set_enabled(view.active.is_some())?;
        self.nodes.set_text(if view.active.is_some() {
            "切换节点"
        } else {
            "连接节点"
        })?;
        self.nodes
            .set_enabled(view.ready && !view.nodes.is_empty())?;
        // Keep the root menu attached, including on Linux.
        for item in self.nodes.items()? {
            self.nodes.remove(&item)?;
        }
        for (id, name) in &view.nodes {
            let current = view.active.as_ref() == Some(id);
            let name = name.replace('&', "&&");
            let label = if current { format!("✓ {name}") } else { name };
            self.nodes.append(&MenuItem::with_id(
                app,
                format!("{NODE}{id}"),
                label,
                !current,
                None::<&str>,
            )?)?;
        }
        self.last = Some(view);
        Ok(())
    }
}

// Called from the serialized client worker. Queue native menu work in order
// without waiting for the event loop while the runtime is locked.
fn enqueue(app: &AppHandle, update: impl FnOnce(&mut Tray) -> tauri::Result<()> + Send + 'static) {
    let handle = app.clone();
    let _ = app.run_on_main_thread(move || {
        if let Some(tray) = handle.try_state::<Mutex<Tray>>() {
            let mut tray = tray.lock().unwrap_or_else(|p| p.into_inner());
            if let Err(error) = update(&mut tray) {
                eprintln!("Tray update failed: {error}");
            }
        }
    });
}

pub fn sync(app: &AppHandle, snapshot: &Snapshot) {
    let view = View::from(snapshot);
    enqueue(app, move |tray| tray.update(view));
}

pub fn busy(app: &AppHandle, label: &'static str) {
    enqueue(app, move |tray| tray.busy(label));
}

pub fn show(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        #[cfg(target_os = "macos")]
        {
            let _ = app.set_activation_policy(tauri::ActivationPolicy::Regular);
            let _ = app.show();
        }
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

fn action(id: &str) -> Option<Action> {
    if id == DISCONNECT {
        return Some(Action::Disconnect);
    }
    let id = id.strip_prefix(NODE)?.parse::<uuid::Uuid>().ok()?;
    Some(Action::Connect { id: id.to_string() })
}

#[cfg(target_os = "macos")]
fn register_menu_bar_position() {
    use objc2_foundation::{NSDictionary, NSNumber, NSString, NSUserDefaults};

    // AppKit appends new items at the left edge, which can be behind the
    // camera housing. A registration-domain fallback never overrides a drag
    // position saved by the user and doesn't write to system preferences.
    let key = NSString::from_str(&format!("NSStatusItem Preferred Position {ID}"));
    let position = NSNumber::new_i32(384);
    // SAFETY: The dictionary contains a single NSString key and NSNumber value.
    unsafe {
        NSUserDefaults::standardUserDefaults().registerDefaults(
            &NSDictionary::<NSString>::from_slices(&[&*key], &[&position]),
        );
    }
}

pub fn setup(app: &AppHandle) -> tauri::Result<()> {
    let show_window = MenuItem::with_id(app, SHOW, "显示主窗口", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, QUIT, "退出", true, None::<&str>)?;
    let status = MenuItem::new(app, "未连接", false, None::<&str>)?;
    let nodes = Submenu::new(app, "连接节点", false)?;
    let disconnect = MenuItem::with_id(app, DISCONNECT, "断开", false, None::<&str>)?;
    let menu = Menu::with_items(
        app,
        &[
            &show_window,
            &PredefinedMenuItem::separator(app)?,
            &status,
            &nodes,
            &disconnect,
            &PredefinedMenuItem::separator(app)?,
            &quit,
        ],
    )?;
    let builder = TrayIconBuilder::with_id(ID)
        .menu(&menu)
        .tooltip("Easy Naive Proxy")
        .on_menu_event(|app, event| match event.id().as_ref() {
            SHOW => show(app),
            QUIT => app.exit(0),
            id => {
                if let Some(action) = action(id) {
                    let app = app.clone();
                    tauri::async_runtime::spawn_blocking(move || {
                        let result = crate::execute(&app, action);
                        if result.is_err() {
                            show(&app);
                        }
                        crate::notify(&app, result.err());
                    });
                }
            }
        });

    let icon = tauri::include_image!("icons/32x32.png");
    #[cfg(target_os = "macos")]
    let builder = {
        register_menu_bar_position();
        // Punch the white N out of the dark tile so macOS can tint the mask.
        let mut rgba = icon.rgba().to_vec();
        for pixel in rgba.as_chunks_mut::<4>().0 {
            let coverage = u16::from(255 - pixel[0].max(34));
            pixel[3] = (u16::from(pixel[3]) * coverage / (255 - 34)) as u8;
            pixel[..3].fill(0);
        }
        builder
            .autosave_name(ID)
            .icon_templated(tauri::image::Image::new_owned(
                rgba,
                icon.width(),
                icon.height(),
            ))
    };
    #[cfg(not(target_os = "macos"))]
    let builder = builder
        .icon(icon)
        .show_menu_on_left_click(false)
        .on_tray_icon_event(|tray, event| {
            use tauri::tray::{MouseButton, MouseButtonState, TrayIconEvent};
            if matches!(
                event,
                TrayIconEvent::Click {
                    button: MouseButton::Left,
                    button_state: MouseButtonState::Up,
                    ..
                }
            ) {
                show(tray.app_handle());
            }
        });

    let icon = builder.build(app)?;
    app.manage(Mutex::new(Tray {
        icon,
        status,
        nodes,
        disconnect,
        last: None,
    }));
    Ok(())
}

// A Linux StatusNotifierItem can be registered even without a visible panel.
#[cfg(target_os = "linux")]
fn has_host() -> bool {
    use dbus::blocking::{stdintf::org_freedesktop_dbus::Properties, Connection};
    use std::time::Duration;
    let Ok(bus) = Connection::new_session() else {
        return false;
    };
    let watcher = "org.kde.StatusNotifierWatcher";
    bus.with_proxy(
        watcher,
        "/StatusNotifierWatcher",
        Duration::from_millis(250),
    )
    .get::<bool>(watcher, "IsStatusNotifierHostRegistered")
    .unwrap_or(false)
}

pub fn on_window_event(window: &Window, event: &WindowEvent) {
    if let WindowEvent::CloseRequested { api, .. } = event {
        if window.label() != "main" || window.app_handle().tray_by_id(ID).is_none() {
            return;
        }
        #[cfg(target_os = "linux")]
        if !has_host() {
            return;
        }
        if window.hide().is_ok() {
            api.prevent_close();
            #[cfg(target_os = "macos")]
            let _ = window
                .app_handle()
                .set_activation_policy(tauri::ActivationPolicy::Accessory);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn main_window_is_fixed_and_cannot_maximize() {
        let config: tauri::Config =
            serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
        let window = config
            .app
            .windows
            .iter()
            .find(|w| w.label == "main")
            .unwrap();
        assert!(
            !window.maximizable && !window.maximized && !window.resizable && !window.fullscreen
        );
        assert!(window.minimizable && window.closable);
    }

    #[test]
    fn only_tray_node_ids_and_disconnect_control_the_runtime() {
        let id = uuid::Uuid::new_v4().to_string();
        assert!(
            matches!(action(&format!("{NODE}{id}")), Some(Action::Connect { id: target }) if target == id)
        );
        assert!(matches!(action(DISCONNECT), Some(Action::Disconnect)));
        for unrelated in [SHOW, QUIT, "copy", "tray:node:", "tray:node:invalid", &id] {
            assert!(action(unrelated).is_none());
        }
    }

    #[test]
    fn tray_tracks_active_profile_and_probe_state() {
        let mut view = View {
            nodes: vec![("a".into(), "A".into()), ("b".into(), "B".into())],
            active: None,
            ready: false,
            failed: false,
        };
        assert_eq!(view.label(), "内核不可用");
        view.ready = true;
        assert_eq!(view.label(), "未连接");
        view.active = Some("a".into());
        assert_eq!(view.label(), "已连接 · A");
        view.active = Some("b".into());
        assert_eq!(view.label(), "已连接 · B");
        view.failed = true;
        assert_eq!(view.label(), "检测失败 · B");
        view.active = None;
        assert_eq!(view.label(), "未连接");
    }
}
