use crate::model::{Node, Settings};
use serde::Serialize;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::io::{self, BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const MAX_LOGS: usize = 80;
const EXITED: &str = "代理内核意外退出";
const UNAVAILABLE: &str = "无法通过代理访问检测地址";

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub active_id: Option<String>,
    pub latency_ms: Option<u64>,
    pub started_at: Option<u64>,
    pub logs: Vec<String>,
    pub core_version: Option<String>,
}

pub struct Runtime {
    data_dir: PathBuf,
    binary: PathBuf,
    version: Option<String>,
    logs: VecDeque<String>,
    active: Option<Session>,
}

// Keep the existing profile only while running so a failed switch can restart it.
// Never serialize or log the profile, the config, or the core's raw stderr.
struct Profile {
    node: Node,
    password: String,
    settings: Settings,
}

struct Session {
    core: Core,
    profile: Profile,
    started_at: u64,
    latency_ms: Option<u64>,
}

struct Core(Child);

impl Core {
    fn alive(&mut self) -> bool {
        matches!(self.0.try_wait(), Ok(None))
    }

    fn stop(&mut self) -> io::Result<()> {
        if self.0.try_wait()?.is_none() {
            self.0.kill()?;
            self.0.wait()?;
        }
        Ok(())
    }
}

impl Drop for Core {
    fn drop(&mut self) {
        let _ = self.stop();
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

pub(crate) fn command(path: &Path) -> Command {
    let mut command = Command::new(path);
    command.stdin(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000); // CREATE_NO_WINDOW
    }
    command
}

fn version(binary: &Path) -> Option<String> {
    let output = command(binary).arg("--version").output().ok()?;
    let text = std::str::from_utf8(&output.stdout)
        .ok()?
        .trim()
        .strip_prefix("naive ")?;
    (output.status.success()
        && !text.is_empty()
        && text.len() < 64
        && text.bytes().all(|b| b.is_ascii_digit() || b == b'.'))
    .then(|| text.to_owned())
}

// Naive splits proxy chains on commas before parsing URL credentials.
fn user_info(text: &str) -> String {
    use std::fmt::Write;
    let mut out = String::new();
    for byte in text.bytes() {
        if byte.is_ascii_alphanumeric() || b"-._~".contains(&byte) {
            out.push(byte as char);
        } else {
            write!(out, "%{byte:02X}").unwrap();
        }
    }
    out
}

impl Profile {
    fn config(&self) -> Value {
        let node = &self.node;
        let host = if node.host.contains(':') {
            format!("[{}]", node.host)
        } else {
            node.host.clone()
        };
        json!({
            "listen": [format!("socks://127.0.0.1:{}", self.settings.socks_port)],
            "proxy": format!("{}://{}:{}@{}:{}", node.protocol, user_info(&node.username),
                             user_info(&self.password), host, node.port),
            "log": "",
        })
    }
}

// The core signals startup only after binding every listener. Never infer
// readiness from a port alone: it might be owned by an unrelated process.
fn startup(stream: impl BufRead) -> Result<(), &'static str> {
    for line in stream.take(65536).lines().map_while(Result::ok) {
        if line.contains("Failed to listen on") {
            return Err("本机端口监听失败");
        }
        if line.ends_with("TEST_MARK_STARTUP") {
            return Ok(());
        }
    }
    Err("代理内核启动失败")
}

fn start_core(binary: &Path, dir: &Path, config: &Value) -> Result<Core, String> {
    const FILE_ERROR: &str = "无法写入临时配置";
    std::fs::create_dir_all(dir).map_err(|_| FILE_ERROR)?;
    // NamedTempFile creates an exclusive 0600 file on Unix. Keep the handle
    // until the child has consumed it, then unlink it even on startup errors.
    let mut file = tempfile::NamedTempFile::new_in(dir).map_err(|_| FILE_ERROR)?;
    serde_json::to_writer(&mut file, config).map_err(|_| FILE_ERROR)?;
    let mut core = Core(
        command(binary)
            .arg(file.path())
            .env("TEST_MARK_STARTUP", "1")
            .stdout(Stdio::null())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|_| "无法执行 naive 内核")?,
    );
    let stderr = core.0.stderr.take().ok_or("无法读取内核启动状态")?;
    let (send, ready) = mpsc::channel();
    std::thread::Builder::new()
        .spawn(move || {
            let mut reader = BufReader::new(stderr);
            let _ = send.send(startup(&mut reader));
            // Continue draining to avoid stalling the core on a full pipe.
            let _ = io::copy(&mut reader, &mut io::sink());
        })
        .map_err(|_| "无法启动内核状态监视器")?;
    ready
        .recv_timeout(Duration::from_secs(5))
        .map_err(|_| "等待代理内核启动超时")??;
    file.close().map_err(|_| "无法移除临时配置，已停止连接")?;
    Ok(core)
}

#[derive(Debug)]
struct ProbeTiming {
    first_byte_ms: Option<u64>,
    total_ms: u64,
}

impl ProbeTiming {
    fn from_curl(output: &[u8], elapsed: Duration) -> Self {
        Self {
            first_byte_ms: first_byte_wait(output, elapsed),
            total_ms: (elapsed.as_millis() as u64).max(1),
        }
    }

    fn display_ms(&self) -> u64 {
        // Missing timing data must not tear down a working proxy.
        self.first_byte_ms.unwrap_or(self.total_ms)
    }

    fn message(&self) -> String {
        let wait = match self.first_byte_ms {
            Some(ms) => format!("首字节等待 {ms} ms"),
            None => "首字节计时不可用".to_owned(),
        };
        format!("代理请求成功，{wait}，总耗时 {} ms", self.total_ms)
    }
}

// Both timestamps refer to the same transfer. time_connect would only measure
// the connection to the local SOCKS listener.
fn first_byte_wait(output: &[u8], elapsed: Duration) -> Option<u64> {
    let mut fields = std::str::from_utf8(output).ok()?.split_ascii_whitespace();
    let mut timestamp = || Duration::try_from_secs_f64(fields.next()?.parse().ok()?).ok();
    let ready = timestamp()?;
    let first = timestamp()?;
    if first.is_zero() || first > elapsed || fields.next().is_some() {
        return None;
    }
    let wait = first.checked_sub(ready)?;
    Some(((wait.as_micros() + 500) / 1000).max(1) as u64)
}

fn probe(socks_port: u16, check_url: &str) -> Result<ProbeTiming, &'static str> {
    let start = Instant::now();
    let result = command(Path::new("curl"))
        .args([
            "--disable",
            "--silent",
            "--fail",
            "--globoff",
            "--proto",
            "=http,https",
            "--connect-timeout",
            "5",
            "--max-time",
            "8",
            "--noproxy",
            "",
            "--proxy",
            &format!("socks5h://127.0.0.1:{socks_port}"),
            "--output",
            if cfg!(windows) { "NUL" } else { "/dev/null" },
            "--write-out",
            "%{time_pretransfer} %{time_starttransfer}",
            "--url",
            check_url,
        ])
        .stderr(Stdio::null())
        .output()
        .map_err(|_| "无法运行系统 curl，无法验证连接")?;
    if !result.status.success() {
        return Err(match result.status.code() {
            Some(28) => "代理请求超时",
            Some(60) => "检测地址的证书验证失败",
            _ => UNAVAILABLE,
        });
    }
    Ok(ProbeTiming::from_curl(&result.stdout, start.elapsed()))
}

impl Session {
    fn check(&mut self) -> Result<ProbeTiming, &'static str> {
        let settings = &self.profile.settings;
        let measured = probe(settings.socks_port, &settings.check_url);
        self.latency_ms = measured.as_ref().ok().map(ProbeTiming::display_ms);
        if !self.core.alive() {
            return Err(EXITED);
        }
        measured
    }
}

impl Runtime {
    pub fn new(data_dir: PathBuf, binary: PathBuf) -> Self {
        Self {
            data_dir,
            version: version(&binary),
            binary,
            logs: VecDeque::new(),
            active: None,
        }
    }

    fn log(&mut self, message: &str) {
        let seconds = now_ms() / 1000;
        if self.logs.len() == MAX_LOGS {
            self.logs.pop_front();
        }
        self.logs.push_back(format!(
            "[{:02}:{:02}:{:02} UTC] {message}",
            seconds / 3600 % 24,
            seconds / 60 % 60,
            seconds % 60
        ));
    }

    pub fn refresh(&mut self) -> bool {
        if self.active.as_mut().is_some_and(|s| !s.core.alive()) {
            self.active = None;
            self.log(EXITED);
            return true;
        }
        false
    }

    pub fn status(&mut self) -> Status {
        self.refresh();
        let session = self.active.as_ref();
        Status {
            active_id: session.map(|s| s.profile.node.id.clone()),
            started_at: session.map(|s| s.started_at),
            latency_ms: session.and_then(|s| s.latency_ms),
            logs: self.logs.iter().cloned().collect(),
            core_version: self.version.clone(),
        }
    }

    fn launch(&mut self, profile: Profile) -> Result<(), String> {
        let mut session = Session {
            core: start_core(&self.binary, &self.data_dir, &profile.config())?,
            profile,
            started_at: now_ms(),
            latency_ms: None,
        };
        let timing = session.check()?;
        self.log(&timing.message());
        self.active = Some(session);
        Ok(())
    }

    fn stop(&mut self) -> Result<Option<Profile>, String> {
        self.refresh();
        if let Some(session) = self.active.as_mut() {
            session.core.stop().map_err(|_| "无法停止当前代理内核")?;
        }
        Ok(self.active.take().map(|s| s.profile))
    }

    pub fn connect(
        &mut self,
        node: Node,
        password: String,
        settings: Settings,
    ) -> Result<Status, String> {
        if self.version.is_none() {
            self.version = version(&self.binary);
            if self.version.is_none() {
                return Err("未找到可用的 naive 内核".into());
            }
        }
        let previous = self.stop()?;
        self.log("正在启动本地代理");
        if let Err(err) = self.launch(Profile {
            node,
            password,
            settings,
        }) {
            self.log(&err);
            let Some(previous) = previous else {
                return Err(err);
            };
            let message = match self.launch(previous) {
                Ok(()) => "已重新连接原节点",
                Err(_) => "原节点也未能恢复，已断开",
            };
            self.log(message);
            return Err(format!("{err}。{message}"));
        }
        Ok(self.status())
    }

    pub fn disconnect(&mut self) -> Result<Status, String> {
        if self.stop()?.is_some() {
            self.log("已断开本地代理");
        }
        Ok(self.status())
    }

    pub fn check(&mut self) -> Result<Status, String> {
        self.refresh();
        let check = self.active.as_mut().ok_or("未连接节点")?.check();
        match check {
            Ok(timing) => self.log(&timing.message()),
            Err(err) => {
                self.log(err);
                return Err(err.into());
            }
        }
        Ok(self.status())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn node() -> Node {
        Node {
            id: "1".into(),
            name: "Local".into(),
            protocol: "quic".into(),
            host: "::1".into(),
            port: 443,
            username: "user@local".into(),
        }
    }

    #[test]
    fn latency_excludes_setup_and_download_but_keeps_full_duration_in_logs() {
        let timing = ProbeTiming::from_curl(b"0.300000 0.412650\r\n", Duration::from_millis(750));
        assert_eq!(timing.display_ms(), 113);
        assert_eq!(timing.total_ms, 750);
        assert!(timing
            .message()
            .contains("首字节等待 113 ms，总耗时 750 ms"));
        let tiny = ProbeTiming::from_curl(b"0.002000 0.002001", Duration::from_millis(12));
        assert_eq!(tiny.display_ms(), 1);
    }

    #[test]
    fn unusable_timestamps_fall_back_to_total_without_logging_output() {
        for data in [
            "",
            "0",
            "0 0",
            "0.2 0.1",
            "-0.01 0.1",
            "0 NaN",
            "0 inf",
            "0 9999",
            "0 0.1 secret",
        ] {
            let timing = ProbeTiming::from_curl(data.as_bytes(), Duration::from_millis(500));
            assert_eq!(timing.first_byte_ms, None);
            assert_eq!(timing.display_ms(), 500);
            assert!(timing.message().contains("计时不可用"));
            assert!(!timing.message().contains("secret"));
        }
    }

    #[test]
    fn credentials_cannot_inject_another_proxy() {
        let profile = Profile {
            node: node(),
            password: "a,/%: é?#".into(),
            settings: Settings::default(),
        };
        let value = profile.config();
        assert_eq!(
            value["proxy"],
            "quic://user%40local:a%2C%2F%25%3A%20%C3%A9%3F%23@[::1]:443"
        );
    }

    #[test]
    fn only_one_loopback_socks_listener_on_default_and_custom_ports() {
        let mut profile = Profile {
            node: node(),
            password: String::new(),
            settings: Settings::default(),
        };
        assert_eq!(
            profile.config()["listen"],
            json!(["socks://127.0.0.1:65500"])
        );
        profile.settings.socks_port = 65501;
        assert_eq!(
            profile.config()["listen"],
            json!(["socks://127.0.0.1:65501"])
        );
    }

    #[test]
    fn require_startup_signal_and_discard_raw_logs() {
        let ready = "[INFO] Listening on socks://127.0.0.1:65500\n";
        assert!(startup(ready.as_bytes()).is_err());
        assert!(startup(format!("{ready}[INFO] TEST_MARK_STARTUP\n").as_bytes()).is_ok());
        let failure = format!("{ready}Failed to listen on http://private:user@localhost\n");
        let err = startup(failure.as_bytes()).unwrap_err();
        assert!(err.contains("端口"));
        assert!(!err.contains("private"));
    }

    #[test]
    fn failed_launch_removes_configuration_and_bounds_logs() {
        let dir = tempfile::tempdir().unwrap();
        let missing = dir.path().join("missing");
        assert!(start_core(&missing, dir.path(), &json!({"password":"dummy"})).is_err());
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);
        let mut runtime = Runtime::new(dir.path().to_owned(), missing);
        assert!(runtime.check().is_err());
        for i in 0..=MAX_LOGS {
            runtime.log(&i.to_string());
        }
        let status = runtime.disconnect().unwrap();
        assert!(status.active_id.is_none());
        assert_eq!(status.logs.len(), MAX_LOGS);
        assert!(status.logs[0].ends_with("] 1"));
    }

    // An authenticated HTTP upstream and a local origin exercise both sides of
    // the actual binary without trusting a test CA or accessing an external site.
    #[test]
    #[ignore = "requires NAIVE_TEST_BIN pointing to a native naive executable and curl"]
    fn local_proxy_chain() {
        use std::io::Write;
        use std::net::{TcpListener, TcpStream};

        let bin = PathBuf::from(std::env::var_os("NAIVE_TEST_BIN").unwrap());
        let dir = tempfile::tempdir().unwrap();
        let bind = || TcpListener::bind("127.0.0.1:0").unwrap();
        let origin = bind();
        let (socks, upstream) = (bind(), bind());
        let settings = Settings {
            socks_port: socks.local_addr().unwrap().port(),
            check_url: format!("http://{}/ok", origin.local_addr().unwrap()),
        };
        let node = Node {
            protocol: "http".into(), // only for this isolated test
            host: "127.0.0.1".into(),
            port: upstream.local_addr().unwrap().port(),
            username: "tester".into(),
            ..node()
        };
        drop(upstream);
        let _upstream = start_core(
            &bin,
            dir.path(),
            &json!({
                "listen": format!("http://tester:temporary@127.0.0.1:{}", node.port),
                "log": ""
            }),
        )
        .unwrap();
        let server = std::thread::spawn(move || {
            for incoming in origin.incoming().take(3) {
                let mut socket = incoming.unwrap();
                socket
                    .set_read_timeout(Some(Duration::from_secs(3)))
                    .unwrap();
                for line in BufReader::new(&socket).lines() {
                    if line.unwrap().is_empty() {
                        break;
                    }
                }
                socket
                    .write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
                    .unwrap();
            }
        });
        drop(socks);
        let mut runtime = Runtime::new(dir.path().into(), bin);
        let status = runtime
            .connect(node.clone(), "temporary".into(), settings.clone())
            .unwrap();
        assert_eq!(status.active_id.as_deref(), Some("1"));
        assert!(status.latency_ms.is_some());
        assert!(status.logs.last().unwrap().contains("首字节等待"));
        runtime.check().unwrap();
        let other = Node {
            id: "2".into(),
            ..node
        };
        assert!(runtime
            .connect(other, "incorrect".into(), settings.clone())
            .is_err());
        let status = runtime.status();
        assert_eq!(status.active_id.as_deref(), Some("1"));
        assert!(status.latency_ms.is_some());
        let output = serde_json::to_string(&status).unwrap();
        for secret in ["tester", "temporary", "incorrect"] {
            assert!(!output.contains(secret));
        }
        assert_eq!(dir.path().read_dir().unwrap().count(), 0);
        assert!(runtime.disconnect().unwrap().active_id.is_none());
        assert!(TcpStream::connect(("127.0.0.1", settings.socks_port)).is_err());
        server.join().unwrap();
    }
}
