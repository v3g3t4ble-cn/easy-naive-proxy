#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod download;
mod model;
mod runtime;
mod tray;

use model::{ImportedProfile, Node, Settings, Store};
use runtime::{Runtime, Status};
use serde::{Deserialize, Serialize};
use std::sync::{Arc, Mutex};
use tauri::{AppHandle, Emitter, Manager};

struct Client {
    store: Store,
    runtime: Runtime,
    exiting: bool,
}

type Shared = Arc<Mutex<Client>>;

#[derive(Serialize)]
struct Snapshot {
    nodes: Vec<Node>,
    settings: Settings,
    defaults: Settings,
    status: Status,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase", deny_unknown_fields)]
enum Action {
    Refresh,
    Import {
        profiles: Vec<ImportedProfile>,
    },
    Edit {
        node: Node,
        password: Option<String>,
    },
    Delete {
        id: String,
    },
    Configure {
        settings: Settings,
    },
    Connect {
        id: String,
    },
    Disconnect,
    Check,
}

impl Client {
    fn apply(&mut self, action: Action) -> Result<Snapshot, String> {
        if self.exiting {
            return Err("客户端正在关闭".into());
        }
        let active = self.runtime.status().active_id;
        match action {
            Action::Refresh => {}
            Action::Import { profiles } => self.store.import(profiles)?,
            Action::Edit { node, password } => {
                if active.as_ref() == Some(&node.id) {
                    return Err("已连接的节点无法编辑".into());
                }
                self.store.edit(node, password)?;
            }
            Action::Delete { id } => {
                if active.as_ref() == Some(&id) {
                    return Err("已连接的节点无法删除".into());
                }
                self.store.delete(&id)?;
            }
            Action::Configure { settings } => {
                if active.is_some() {
                    return Err("连接期间无法修改设置".into());
                }
                self.store.save_settings(settings)?;
            }
            Action::Connect { id } => {
                let (node, password) = self.store.credentials(&id)?;
                self.runtime
                    .connect(node, password, self.store.settings()?)?;
            }
            Action::Disconnect => {
                self.runtime.disconnect()?;
            }
            Action::Check => {
                self.runtime.check()?;
            }
        }
        Ok(Snapshot {
            nodes: self.store.nodes()?,
            settings: self.store.settings()?,
            defaults: Settings::default(),
            status: self.runtime.status(),
        })
    }
}

// Both the window and the tray use the same serialized runtime and SQLite store.
fn execute(app: &AppHandle, action: Action) -> Result<Snapshot, String> {
    let state = app.state::<Shared>();
    let mut client = state.lock().map_err(|_| "客户端状态不可用")?;
    match &action {
        Action::Connect { .. } => tray::busy(app, "正在连接"),
        Action::Disconnect => tray::busy(app, "正在断开"),
        _ => {}
    }
    let result = client.apply(action);
    match &result {
        Ok(snapshot) => tray::sync(app, snapshot),
        Err(_) => {
            // A failed switch may have reconnected the previous profile.
            if let Ok(snapshot) = client.apply(Action::Refresh) {
                tray::sync(app, &snapshot);
            }
        }
    }
    result
}

fn notify(app: &AppHandle, error: Option<String>) {
    let _ = app.emit_to("main", "client-changed", error);
}

// Hidden webviews can suspend browser timers. Monitor the child natively.
fn monitor(app: AppHandle) {
    std::thread::spawn(move || loop {
        std::thread::sleep(std::time::Duration::from_secs(5));
        let state = app.state::<Shared>();
        let Ok(mut client) = state.try_lock() else {
            continue;
        };
        if client.exiting {
            break;
        }
        if client.runtime.refresh() {
            if let Ok(snapshot) = client.apply(Action::Refresh) {
                tray::sync(&app, &snapshot);
            }
            drop(client);
            notify(&app, Some("代理内核已退出".into()));
        }
    });
}

#[tauri::command]
async fn request(app: AppHandle, action: Action) -> Result<Snapshot, String> {
    tauri::async_runtime::spawn_blocking(move || execute(&app, action))
        .await
        .map_err(|_| "本地操作中断")?
}

fn main() {
    let builder = tauri::Builder::default();
    #[cfg(target_os = "macos")]
    let builder = builder.menu(|app| {
        use tauri::menu::{Menu, SubmenuBuilder};
        // Keep native editing and window shortcuts without Zoom or Full Screen.
        let application = SubmenuBuilder::new(app, &app.package_info().name)
            .about(None)
            .separator()
            .services()
            .separator()
            .hide()
            .hide_others()
            .show_all()
            .separator()
            .quit()
            .build()?;
        let edit = SubmenuBuilder::new(app, "编辑")
            .undo()
            .redo()
            .separator()
            .cut()
            .copy()
            .paste()
            .select_all()
            .build()?;
        let window = SubmenuBuilder::new(app, "窗口")
            .minimize()
            .close_window()
            .build()?;
        Menu::with_items(app, &[&application, &edit, &window])
    });
    builder
        .setup(|app| {
            let directory = app.path().app_local_data_dir()?;
            let store = Store::open(&directory).map_err(std::io::Error::other)?;
            let binary = std::env::current_exe()?.with_file_name(if cfg!(windows) {
                "naive.exe"
            } else {
                "naive"
            });
            let runtime = Runtime::new(directory, binary);
            app.manage(Arc::new(Mutex::new(Client {
                store,
                runtime,
                exiting: false,
            })));
            if let Err(error) = tray::setup(app.handle()) {
                eprintln!("Tray unavailable: {error}");
            }
            monitor(app.handle().clone());
            Ok(())
        })
        .on_window_event(tray::on_window_event)
        .invoke_handler(tauri::generate_handler![request, download::download_config])
        .build(tauri::generate_context!())
        .expect("无法启动 Easy Naive Proxy")
        .run(|app, event| {
            #[cfg(target_os = "macos")]
            if let tauri::RunEvent::Reopen { .. } = event {
                tray::show(app);
            }
            if let tauri::RunEvent::Exit = event {
                let state = app.state::<Shared>();
                let mut client = state.lock().unwrap_or_else(|p| p.into_inner());
                client.exiting = true;
                let _ = client.runtime.disconnect();
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn importing_nodes_is_atomic_and_keeps_existing_passwords() {
        let dir = tempfile::tempdir().unwrap();
        let mut client = Client {
            store: Store::open(dir.path()).unwrap(),
            runtime: Runtime::new(dir.path().to_owned(), dir.path().join("naive")),
            exiting: false,
        };
        let profile = |host: &str, password: &str| {
            serde_json::json!({
                "id": "untrusted", "host": host, "username": "user", "password": password,
                "name": "node", "protocol": "https", "port": 443
            })
        };
        let import = |profiles: Vec<serde_json::Value>| {
            serde_json::from_value(serde_json::json!({"type":"import","profiles":profiles}))
                .unwrap()
        };
        let first = profile("server.example", "private-original");
        let second = profile("other.example", "private-second");
        let bad = profile("invalid/host", "private-invalid");
        assert!(client.apply(import(vec![first.clone(), bad])).is_err());
        assert!(client.store.nodes().unwrap().is_empty());
        let state = client
            .apply(import(vec![first.clone(), first.clone()]))
            .unwrap();
        assert_eq!(state.nodes.len(), 1);
        assert_ne!(state.nodes[0].id, "untrusted");
        assert!(client.apply(import(vec![first])).is_err());
        let state = client
            .apply(import(vec![profile("SERVER.example", "changed"), second]))
            .unwrap();
        assert_eq!(state.nodes.len(), 2);
        assert_eq!(
            client.store.credentials(&state.nodes[0].id).unwrap().1,
            "private-original"
        );
        assert_eq!(
            client.store.credentials(&state.nodes[1].id).unwrap().1,
            "private-second"
        );
        assert!(!serde_json::to_string(&state).unwrap().contains("private-"));
        assert!(state.status.active_id.is_none());
    }

    #[test]
    fn fresh_install_and_reopen_have_no_node_or_connection_history() {
        let dir = tempfile::tempdir().unwrap();
        for _ in 0..2 {
            let mut client = Client {
                store: Store::open(dir.path()).unwrap(),
                runtime: Runtime::new(dir.path().to_owned(), dir.path().join("naive")),
                exiting: false,
            };
            let state = client.apply(Action::Refresh).unwrap();
            assert!(state.nodes.is_empty());
            assert!(state.status.active_id.is_none());
            assert!(state.status.started_at.is_none());
            assert!(state.status.latency_ms.is_none());
            assert!(state.status.logs.is_empty());
            assert!(state.status.core_version.is_none());
            assert_eq!(state.settings.check_url, state.defaults.check_url);
            assert_eq!(state.settings.socks_port, state.defaults.socks_port);
            assert_eq!(state.defaults.socks_port, 65500);
        }
    }
}
