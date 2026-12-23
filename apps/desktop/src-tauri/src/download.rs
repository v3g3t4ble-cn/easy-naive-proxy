use crate::runtime::command;
use std::io::{Read, Write};
use std::path::Path;
use std::process::Stdio;
use url::Url;

const LIMIT: usize = 512 * 1024;
const INVALID: &str = "配置网址无效";
const FAILED: &str = "无法下载节点配置";
const TOO_LARGE: &str = "节点配置超过 512 KiB";

fn config_url(input: &str) -> Result<Url, &'static str> {
    if input.len() > 8192
        || input.chars().any(|c| c.is_whitespace() || c.is_control())
        || input.contains(['\\', '"'])
        || input
            .split(['?', '#'])
            .next()
            .unwrap_or_default()
            .contains('@')
        || !input
            .split_once("://")
            .is_some_and(|(_, rest)| !rest.starts_with('/'))
    {
        return Err(INVALID);
    }
    let mut url = Url::parse(input).map_err(|_| INVALID)?;
    if !matches!(url.scheme(), "http" | "https")
        || !url.has_host()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port() == Some(0)
    {
        return Err(INVALID);
    }
    url.set_fragment(None);
    Ok(url)
}

fn download(input: &str) -> Result<String, &'static str> {
    let url = config_url(input)?;
    // Subscription tokens must not appear in the process list or error output.
    // Use curl's stdin config with a validated URL, no shell or temporary file.
    let mut child = command(Path::new("curl"))
        .args([
            "--disable",
            "--silent",
            "--fail",
            "--globoff",
            "--noproxy",
            "*",
            "--proto",
            "=http,https",
            "--location",
            "--max-redirs",
            "3",
            "--proto-redir",
            "=https",
            "--disallow-username-in-url",
            "--connect-timeout",
            "5",
            "--max-time",
            "12",
            "--max-filesize",
            &LIMIT.to_string(),
            "--write-out",
            "%{http_code}",
            "--config",
            "-",
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|_| "无法运行系统 curl")?;
    // Bound chunked responses independently of Content-Length and curl version.
    let mut bytes = Vec::new();
    let result = (|| {
        let mut stdin = child.stdin.take().ok_or(FAILED)?;
        writeln!(stdin, "url = \"{}\"", url.as_str()).map_err(|_| FAILED)?;
        drop(stdin);
        child
            .stdout
            .take()
            .ok_or(FAILED)?
            .take((LIMIT + 4) as u64)
            .read_to_end(&mut bytes)
            .map_err(|_| FAILED)?;
        if bytes.len() > LIMIT + 3 {
            return Err(TOO_LARGE);
        }
        Ok(())
    })();
    if result.is_err() {
        let _ = child.kill();
    }
    let status = child.wait().map_err(|_| FAILED)?;
    result?;
    match status.code() {
        Some(0) => {}
        Some(28) => return Err("下载节点配置超时"),
        Some(63) => return Err(TOO_LARGE),
        _ => return Err(FAILED),
    }
    let len = bytes.len().checked_sub(3).ok_or(FAILED)?;
    if bytes[len] != b'2' {
        return Err(FAILED);
    }
    bytes.truncate(len);
    String::from_utf8(bytes).map_err(|_| "节点配置编码无效")
}

// Keep network I/O outside the runtime mutex so the tray remains responsive.
#[tauri::command]
pub async fn download_config(url: String) -> Result<String, String> {
    tauri::async_runtime::spawn_blocking(move || download(&url).map_err(str::to_owned))
        .await
        .map_err(|_| FAILED.to_owned())?
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader};
    use std::net::TcpListener;

    #[test]
    fn only_plain_http_or_https_config_urls_are_downloadable() {
        for url in [
            "file:///etc/passwd",
            "quic://user:secret@node",
            "https://user:secret@node",
            "https://user@node",
            "https://node:0",
            "https://node/path\noutput=secret",
            "https:///invalid",
            "https://example.org/\"secret",
            "https://host\\secret",
        ] {
            assert_eq!(config_url(url).unwrap_err(), INVALID);
        }
        assert_eq!(
            config_url("https://example.org/file?token=x#name")
                .unwrap()
                .as_str(),
            "https://example.org/file?token=x"
        );
    }

    fn fetch(status: &str, body: Vec<u8>) -> Result<String, &'static str> {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!(
            "http://{}/nodes?token=private",
            listener.local_addr().unwrap()
        );
        let response = format!("HTTP/1.1 {status}\r\nConnection: close\r\n\r\n");
        let server = std::thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();
            let mut lines = BufReader::new(&conn).lines();
            assert_eq!(
                lines.next().unwrap().unwrap(),
                "GET /nodes?token=private HTTP/1.1"
            );
            for line in lines {
                if line.unwrap().is_empty() {
                    break;
                }
            }
            conn.write_all(response.as_bytes()).unwrap();
            let _ = conn.write_all(&body);
        });
        let result = download(&url);
        server.join().unwrap();
        result
    }

    #[test]
    fn fetches_utf8_and_rejects_http_failures_and_oversized_bodies() {
        let body = "https://user:private@server.example#节点";
        assert_eq!(fetch("200 OK", body.as_bytes().to_vec()).unwrap(), body);
        assert_eq!(
            fetch("404 Not Found", body.as_bytes().to_vec()).unwrap_err(),
            FAILED
        );
        assert_eq!(
            fetch("302 Found", body.as_bytes().to_vec()).unwrap_err(),
            FAILED
        );
        assert_eq!(fetch("200 OK", vec![0; LIMIT + 5]).unwrap_err(), TOO_LARGE);
    }
}
