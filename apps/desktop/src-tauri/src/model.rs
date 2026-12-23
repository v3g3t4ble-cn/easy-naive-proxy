//! Connection credentials and preferences live in SQLite. Never serialize passwords in Node.
use rusqlite::{params, Connection, OptionalExtension, Row, TransactionBehavior};
use serde::{Deserialize, Serialize};
use std::{net::IpAddr, path::Path};
use url::{Host, Url};
use uuid::Uuid;

type Result<T> = std::result::Result<T, String>;
const MISSING: &str = "节点不存在";
const LEGACY_MISSING: &str = "无法读取旧密码，请重新填写 URL";

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Node {
    #[serde(default)]
    pub id: String,
    pub name: String,
    pub host: String,
    pub port: u16,
    pub protocol: String,
    pub username: String,
}

#[derive(Deserialize)]
pub struct ImportedProfile {
    #[serde(flatten)]
    node: Node,
    password: String,
}

impl Node {
    fn from_row(row: &Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get(0)?,
            name: row.get(1)?,
            host: row.get(2)?,
            port: row.get(3)?,
            protocol: row.get(4)?,
            username: row.get(5)?,
        })
    }

    fn validate(&mut self) -> Result<()> {
        self.name = self.name.trim().to_owned();
        if self.name.is_empty()
            || self.name.chars().count() > 100
            || self.name.contains(char::is_control)
        {
            return Err("节点名称需要 1 至 100 个字符".into());
        }
        if !matches!(self.protocol.as_str(), "https" | "quic") || self.port == 0 {
            return Err("节点协议或端口无效".into());
        }
        if self.username.trim().is_empty()
            || self.username.contains(':')
            || self.username.contains(char::is_control)
            || self.username.len() > 256
        {
            return Err("节点用户名无效".into());
        }

        // Only accept a host, never a complete URL or a second proxy in the chain.
        let host = self.host.trim();
        self.host = if let Ok(ip) = host.parse::<IpAddr>() {
            ip.to_string()
        } else {
            match Host::parse(host) {
                Ok(Host::Ipv6(ip)) => ip.to_string(),
                Ok(Host::Domain(domain)) if !host.contains('%') && valid_domain(&domain) => domain,
                _ => return Err("服务器地址无效".into()),
            }
        };
        Ok(())
    }
}

fn valid_domain(domain: &str) -> bool {
    domain.len() <= 253
        && domain.split('.').all(|label| {
            !label.is_empty()
                && label.len() <= 63
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Settings {
    pub socks_port: u16,
    pub check_url: String,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            socks_port: 65500,
            check_url: "https://example.com/".into(),
        }
    }
}

impl Settings {
    fn validate(&mut self) -> Result<()> {
        if self.socks_port == 0 {
            return Err("监听端口范围为 1 至 65535".into());
        }
        let raw = self.check_url.trim();
        let url = Url::parse(raw).map_err(|_| "检测地址无效")?;
        if raw.len() > 2048
            || raw.contains(char::is_whitespace)
            || raw.contains(char::is_control)
            || !matches!(url.scheme(), "http" | "https")
            || !url.has_host()
            || url.port() == Some(0)
            || !url.username().is_empty()
            || url.password().is_some()
        {
            return Err("检测地址无效".into());
        }
        self.check_url = url.to_string();
        Ok(())
    }
}

fn validate_password(password: &str) -> Result<()> {
    if password.is_empty() || password.len() > 1024 || password.contains(char::is_control) {
        return Err("节点密码无效".into());
    }
    Ok(())
}

// Only old rows without a local password can reach this read-only fallback.
fn legacy_password(id: &str) -> Result<String> {
    if Uuid::parse_str(id).map_err(|_| MISSING)?.to_string() != id {
        return Err(MISSING.into());
    }
    keyring::Entry::new("io.github.v3g3t4ble-cn.easy-naive-proxy.node", id)
        .and_then(|entry| entry.get_password())
        .map_err(|_| LEGACY_MISSING.into())
}

fn db_error(_: rusqlite::Error) -> String {
    "无法读写本地数据库".into()
}

pub struct Store {
    db: Connection,
}

impl Store {
    pub fn open(data_dir: &Path) -> Result<Self> {
        std::fs::create_dir_all(data_dir).map_err(|_| "无法创建客户端数据目录")?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(data_dir, std::fs::Permissions::from_mode(0o700))
                .map_err(|_| "无法设置客户端数据目录权限")?;
        }
        let path = data_dir.join("nodes.sqlite3");
        let db = Connection::open(&path).map_err(db_error)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600))
                .map_err(|_| "无法设置本地数据库权限")?;
        }
        Self::init(db)
    }

    fn init(mut db: Connection) -> Result<Self> {
        db.pragma_update(None, "secure_delete", true)
            .map_err(db_error)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(db_error)?;
        tx.execute_batch(
            "CREATE TABLE IF NOT EXISTS nodes (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, host TEXT NOT NULL,
                port INTEGER NOT NULL, protocol TEXT NOT NULL, username TEXT NOT NULL,
                password TEXT NOT NULL
             );
             CREATE TABLE IF NOT EXISTS settings (
                id INTEGER PRIMARY KEY CHECK(id=1), socks_port INTEGER NOT NULL,
                check_url TEXT NOT NULL
             );",
        )
        .map_err(db_error)?;
        // NULL marks a pre-0.1.8 credential. Do not unlock the OS vault at startup.
        let has_password: bool = tx
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM pragma_table_info('nodes') WHERE name='password')",
                [],
                |row| row.get(0),
            )
            .map_err(db_error)?;
        if !has_password {
            tx.execute("ALTER TABLE nodes ADD COLUMN password TEXT", [])
                .map_err(db_error)?;
        }
        // Older schemas require an HTTP port on every write, with or without a switch.
        for column in ["http_enabled", "http_port"] {
            let exists: bool = tx
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM pragma_table_info('settings') WHERE name=?1)",
                    [column],
                    |row| row.get(0),
                )
                .map_err(db_error)?;
            if exists {
                tx.execute(&format!("ALTER TABLE settings DROP COLUMN {column}"), [])
                    .map_err(db_error)?;
            }
        }
        tx.commit().map_err(db_error)?;
        Ok(Self { db })
    }

    pub fn nodes(&self) -> Result<Vec<Node>> {
        let mut stmt = self
            .db
            .prepare("SELECT id,name,host,port,protocol,username FROM nodes ORDER BY rowid")
            .map_err(db_error)?;
        let rows = stmt.query_map([], Node::from_row).map_err(db_error)?;
        rows.collect::<rusqlite::Result<Vec<_>>>().map_err(db_error)
    }

    pub fn edit(&self, mut node: Node, password: Option<String>) -> Result<()> {
        if node.id.is_empty() {
            return Err(MISSING.into());
        }
        node.validate()?;
        if let Some(p) = &password {
            validate_password(p)?;
        }
        // A single statement commits the password and its endpoint together.
        // Never reuse an old secret when changing the server or account.
        let changed = self
            .db
            .execute(
                "UPDATE nodes SET name=?2,host=?3,port=?4,protocol=?5,username=?6,
                 password=COALESCE(?7,password)
                 WHERE id=?1 AND (?7 IS NOT NULL OR (host=?3 AND port=?4 AND protocol=?5 AND username=?6))",
                params![
                    node.id,
                    node.name,
                    node.host,
                    node.port,
                    node.protocol,
                    node.username,
                    password
                ],
            )
            .map_err(db_error)?;
        if changed != 1 {
            return Err(if password.is_none() {
                "节点信息已变更，请重新填写 URL"
            } else {
                MISSING
            }
            .into());
        }
        Ok(())
    }

    pub fn import(&mut self, profiles: Vec<ImportedProfile>) -> Result<()> {
        if !(1..=256).contains(&profiles.len()) {
            return Err("导入节点数量无效".into());
        }
        let tx = self.db.transaction().map_err(db_error)?;
        let mut added = 0;
        // Never trust an imported id or overwrite existing credentials. The
        // duplicate check also sees rows inserted earlier in this transaction.
        for ImportedProfile { mut node, password } in profiles {
            node.validate()?;
            validate_password(&password)?;
            added += tx
                .execute(
                    "INSERT INTO nodes(id,name,host,port,protocol,username,password)
                 SELECT ?1,?2,?3,?4,?5,?6,?7 WHERE NOT EXISTS (
                    SELECT 1 FROM nodes WHERE host=?3 AND port=?4 AND protocol=?5 AND username=?6
                 )",
                    params![
                        Uuid::new_v4().to_string(),
                        node.name,
                        node.host,
                        node.port,
                        node.protocol,
                        node.username,
                        password
                    ],
                )
                .map_err(db_error)?;
        }
        if added == 0 {
            return Err("节点已存在".into());
        }
        tx.commit().map_err(db_error)
    }

    pub fn delete(&self, id: &str) -> Result<()> {
        if self
            .db
            .execute("DELETE FROM nodes WHERE id=?1", [id])
            .map_err(db_error)?
            != 1
        {
            return Err(MISSING.into());
        }
        Ok(())
    }

    pub fn credentials(&self, id: &str) -> Result<(Node, String)> {
        self.load_credentials(id, legacy_password)
    }

    fn load_credentials(
        &self,
        id: &str,
        read_legacy: impl FnOnce(&str) -> Result<String>,
    ) -> Result<(Node, String)> {
        let (mut node, password) = self
            .db
            .query_row(
                "SELECT id,name,host,port,protocol,username,password FROM nodes WHERE id=?1",
                [id],
                |row| Ok((Node::from_row(row)?, row.get::<_, Option<String>>(6)?)),
            )
            .optional()
            .map_err(db_error)?
            .ok_or(MISSING)?;
        node.validate()?;
        if let Some(password) = password {
            validate_password(&password)?;
            return Ok((node, password));
        }

        // Only migrate on the first connection. A denied prompt must leave the
        // record editable. Do not hold a write lock while waiting for the OS.
        let password = read_legacy(&node.id)?;
        validate_password(&password)?;
        let changed = self
            .db
            .execute(
                "UPDATE nodes SET password=?1 WHERE id=?2 AND password IS NULL
             AND host=?3 AND port=?4 AND username=?5 AND protocol=?6",
                params![
                    password,
                    node.id,
                    node.host,
                    node.port,
                    node.username,
                    node.protocol
                ],
            )
            .map_err(db_error)?;
        if changed != 1 {
            return Err("节点已变更，请重新连接".into());
        }
        Ok((node, password))
    }

    pub fn settings(&self) -> Result<Settings> {
        let mut settings = self
            .db
            .query_row(
                "SELECT socks_port,check_url FROM settings WHERE id=1",
                [],
                |r| {
                    Ok(Settings {
                        socks_port: r.get(0)?,
                        check_url: r.get(1)?,
                    })
                },
            )
            .optional()
            .map_err(db_error)?
            .unwrap_or_default();
        settings.validate()?;
        Ok(settings)
    }

    pub fn save_settings(&self, mut settings: Settings) -> Result<Settings> {
        settings.validate()?;
        self.db
            .execute(
                "INSERT OR REPLACE INTO settings(id,socks_port,check_url) VALUES(1,?1,?2)",
                params![settings.socks_port, settings.check_url],
            )
            .map_err(db_error)?;
        Ok(settings)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn store() -> Store {
        Store::init(Connection::open_in_memory().unwrap()).unwrap()
    }

    fn node() -> Node {
        Node {
            id: String::new(),
            name: "测试".into(),
            protocol: "https".into(),
            host: "Example.COM".into(),
            port: 443,
            username: "reader".into(),
        }
    }

    fn add(db: &mut Store, password: &str) -> Node {
        db.import(vec![ImportedProfile {
            node: node(),
            password: password.into(),
        }])
        .unwrap();
        db.nodes().unwrap().pop().unwrap()
    }

    #[test]
    fn edit_cannot_add_a_node() {
        let db = store();
        assert!(db.edit(node(), None).is_err());
        assert!(db.edit(node(), Some("pass".into())).is_err());
        assert!(db.nodes().unwrap().is_empty());
    }

    #[test]
    fn edits_preserve_password_unless_replaced() {
        let mut db = store();
        let mut n = add(&mut db, "first");
        assert_eq!(n.host, "example.com");
        assert_eq!(db.nodes().unwrap().len(), 1);
        n.name = "其他".into();
        db.edit(n.clone(), None).unwrap();
        assert_eq!(db.credentials(&n.id).unwrap().1, "first");
        db.edit(n.clone(), Some("second".into())).unwrap();
        assert_eq!(db.credentials(&n.id).unwrap().1, "second");
        db.delete(&n.id).unwrap();
        assert!(db.nodes().unwrap().is_empty());
        assert!(db.credentials(&n.id).is_err());
        assert!(db.edit(n, Some("third".into())).is_err());
    }

    #[test]
    fn credentials_persist_in_sqlite_but_stay_out_of_node_lists() {
        let dir = tempfile::tempdir().unwrap();
        let mut db = Store::open(dir.path()).unwrap();
        let n = add(&mut db, "private-local-pass");
        let json = serde_json::to_string(&db.nodes().unwrap()).unwrap();
        assert!(!json.contains("password") && !json.contains("private-local-pass"));
        drop(db);
        let reopened = Store::open(dir.path()).unwrap();
        let (_, password) = reopened
            .load_credentials(&n.id, |_| panic!("unexpected legacy read"))
            .unwrap();
        assert_eq!(password, "private-local-pass");
        let secure_delete: i64 = reopened
            .db
            .pragma_query_value(None, "secure_delete", |r| r.get(0))
            .unwrap();
        assert_eq!(secure_delete, 1);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                dir.path().metadata().unwrap().permissions().mode() & 0o777,
                0o700
            );
            assert_eq!(
                dir.path()
                    .join("nodes.sqlite3")
                    .metadata()
                    .unwrap()
                    .permissions()
                    .mode()
                    & 0o777,
                0o600
            );
        }
        reopened.delete(&n.id).unwrap();
        drop(reopened);
        assert!(Store::open(dir.path()).unwrap().nodes().unwrap().is_empty());
    }

    fn legacy_store(dir: &Path) -> Store {
        let db = Connection::open(dir.join("nodes.sqlite3")).unwrap();
        db.execute_batch(
            "CREATE TABLE nodes(id TEXT PRIMARY KEY, name TEXT NOT NULL, host TEXT NOT NULL,
              port INTEGER NOT NULL, protocol TEXT NOT NULL, username TEXT NOT NULL);
             INSERT INTO nodes VALUES('old','Old','example.org',443,'https','reader');",
        )
        .unwrap();
        drop(db);
        Store::open(dir).unwrap()
    }

    #[test]
    fn old_password_imports_once_and_survives_restart() {
        let dir = tempfile::tempdir().unwrap();
        let db = legacy_store(dir.path());
        assert_eq!(db.nodes().unwrap().len(), 1);
        let (_, password) = db
            .load_credentials("old", |id| {
                assert_eq!(id, "old");
                Ok("previous".into())
            })
            .unwrap();
        assert_eq!(password, "previous");
        drop(db);
        let reopened = Store::open(dir.path()).unwrap();
        assert_eq!(
            reopened
                .load_credentials("old", |_| panic!("already imported"))
                .unwrap()
                .1,
            "previous"
        );
    }

    #[test]
    fn unavailable_old_password_can_be_replaced_or_deleted() {
        let dir = tempfile::tempdir().unwrap();
        let db = legacy_store(dir.path());
        assert!(db
            .load_credentials("old", |_| Err(LEGACY_MISSING.into()))
            .is_err());
        let n = db.nodes().unwrap().remove(0);
        db.edit(n, Some("replacement".into())).unwrap();
        assert_eq!(db.credentials("old").unwrap().1, "replacement");
        db.delete("old").unwrap();
        assert!(db.nodes().unwrap().is_empty());
    }

    #[test]
    fn migration_never_overwrites_a_new_password() {
        let dir = tempfile::tempdir().unwrap();
        let db = legacy_store(dir.path());
        let updated = db.nodes().unwrap().remove(0);
        assert!(db
            .load_credentials("old", |_| {
                db.edit(updated, Some("new".into()))?;
                Ok("stale".into())
            })
            .is_err());
        assert_eq!(db.credentials("old").unwrap().1, "new");
    }

    #[test]
    fn endpoint_change_requires_a_new_password() {
        let mut db = store();
        let saved = add(&mut db, "original");
        let mut changed = saved.clone();
        changed.host = "other.example.org".into();
        assert!(db.edit(changed.clone(), None).is_err());
        assert!(db.edit(changed.clone(), Some(String::new())).is_err());
        let (original, password) = db.credentials(&saved.id).unwrap();
        assert_eq!(original.host, saved.host);
        assert_eq!(password, "original");
        db.edit(changed.clone(), Some("replacement".into()))
            .unwrap();
        let (updated, password) = db.credentials(&saved.id).unwrap();
        assert_eq!(updated.host, changed.host);
        assert_eq!(password, "replacement");
    }

    #[test]
    fn failed_sql_delete_preserves_node_and_password() {
        let mut db = store();
        let n = add(&mut db, "original");
        db.db
            .execute_batch(
                "PRAGMA foreign_keys = ON;
             CREATE TABLE pinned (node TEXT REFERENCES nodes(id) DEFERRABLE INITIALLY DEFERRED);
             INSERT INTO pinned SELECT id FROM nodes;",
            )
            .unwrap();
        assert!(db.delete(&n.id).is_err());
        assert_eq!(db.credentials(&n.id).unwrap().1, "original");
    }

    #[test]
    fn only_single_hosts_are_accepted() {
        let mut n = node();
        for bad in [
            "",
            "http://example.com",
            "a,b",
            "user@host",
            "a..b",
            "foo:80",
            "1.2.3.4/path",
        ] {
            n.host = bad.into();
            assert!(n.validate().is_err(), "{bad}");
        }
        n.host = "[::1]".into();
        n.validate().unwrap();
        assert_eq!(n.host, "::1");
    }

    #[test]
    fn settings_expose_only_socks_port_and_check_url() {
        let settings = store().settings().unwrap();
        assert_eq!(
            serde_json::to_value(&settings).unwrap(),
            serde_json::json!({"socksPort": 65500, "checkUrl": settings.check_url})
        );
    }

    #[test]
    fn migration_keeps_socks_settings_for_both_legacy_schemas() {
        for with_switch in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let legacy = Connection::open(dir.path().join("nodes.sqlite3")).unwrap();
            legacy
                .execute_batch(
                    "CREATE TABLE settings (
                        id INTEGER PRIMARY KEY CHECK(id=1), socks_port INTEGER NOT NULL,
                        http_port INTEGER NOT NULL, check_url TEXT NOT NULL
                     );
                     INSERT INTO settings VALUES(1, 1099, 8111, 'https://example.org/check');",
                )
                .unwrap();
            if with_switch {
                legacy
                    .execute_batch(
                        "ALTER TABLE settings ADD COLUMN http_enabled INTEGER NOT NULL DEFAULT 0;
                         UPDATE settings SET http_enabled=1;",
                    )
                    .unwrap();
            }
            drop(legacy);

            let db = Store::open(dir.path()).unwrap();
            assert_eq!(
                db.db
                    .prepare("SELECT * FROM settings")
                    .unwrap()
                    .column_names(),
                ["id", "socks_port", "check_url"]
            );
            let mut settings = db.settings().unwrap();
            assert_eq!(settings.socks_port, 1099);
            assert_eq!(settings.check_url, "https://example.org/check");
            settings.socks_port = 65500;
            db.save_settings(settings).unwrap();
            drop(db);

            let saved = Store::open(dir.path()).unwrap().settings().unwrap();
            assert_eq!(saved.socks_port, 65500);
            assert_eq!(saved.check_url, "https://example.org/check");
        }
    }

    #[test]
    fn validation_errors_do_not_overwrite_settings() {
        let db = store();
        let mut value = db.settings().unwrap();
        value.socks_port = 8111;
        db.save_settings(value.clone()).unwrap();
        value.check_url = "https://reader:password@example.com/".into();
        assert!(db.save_settings(value).is_err());
        let mut value = db.settings().unwrap();
        assert_eq!(value.check_url, Settings::default().check_url);
        value.socks_port = 0;
        assert!(db.save_settings(value).is_err());
        assert_eq!(db.settings().unwrap().socks_port, 8111);
    }
}
