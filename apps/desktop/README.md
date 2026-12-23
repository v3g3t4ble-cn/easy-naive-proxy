# Easy Naive Proxy 桌面客户端

客户端使用 Tauri 2、Rust、React、TypeScript 和 Ant Design X，打包时附带 `naive` 内核。同一时间可连接一个节点，切换失败时会尝试恢复原节点。

## 安装与运行

在 [GitHub Releases](https://github.com/v3g3t4ble-cn/easy-naive-proxy/releases/latest) 按操作系统和处理器架构下载客户端。Windows 和 Linux 便携版需要保留解压后的目录结构，主程序和 `naive` 内核应放在同一目录。

| 系统 | 启动方法 | 托盘操作 |
| --- | --- | --- |
| macOS 13 及以上 | 打开通用 DMG 或解压 ZIP，支持 Apple Silicon 和 Intel。将 `Easy Naive Proxy.app` 放入「应用程序」并打开 | 点击屏幕右上角菜单栏的 N 图标，选择「显示主窗口」 |
| Windows x64 | 运行 `setup.exe` 安装包，或解压 ZIP 后运行 `easy-naive-proxy.exe`。需要 WebView2 运行时 | 左键点击通知区域图标显示主窗口，右键打开菜单 |
| Linux x64 / ARM64 | 使用发行版的包管理器安装 DEB 或 RPM，也可解压 tar.gz 并运行 `./easy-naive-proxy`。便携包在 Ubuntu 24.04 上构建，需要兼容的 glibc、GTK 3、WebKitGTK 4.1 和 D-Bus | 在支持 StatusNotifierItem 的面板中打开菜单，点击方式取决于桌面环境 |

v0.1.11 的 Linux x64 包需要 glibc 2.34 或更新版本，ARM64 包需要 glibc 2.39 或更新版本。ARM64 推荐使用 Ubuntu 24.04 或更新版本。可用 `getconf GNU_LIBC_VERSION` 检查本机版本。

从网址下载配置和检测连接需要系统 `curl`。macOS 包使用本地签名，未经过 Apple 公证。Windows 安装包和便携包未签名。可将下载文件的 SHA-256 与同一版本的 `SHA256SUMS` 对照。

## 托盘与后台运行

主窗口固定为 520 × 430，可以最小化，不能最大化或全屏。托盘菜单显示连接状态和当前节点。用「连接节点」或「切换节点」选择已保存的节点，当前节点旁有勾选标记。没有节点时，选择「显示主窗口」，再点击「添加节点」。

- **关闭窗口** 托盘可用时，隐藏窗口并保持代理运行。在托盘中选择「显示主窗口」即可恢复。
- **断开** 停止本机 SOCKS5 代理，客户端仍在运行。
- **退出** 断开代理并关闭客户端。macOS 也可按 `⌘ Q`。

在 macOS 上，关闭主窗口后程序坞图标会隐藏，右上角菜单栏保留 N 图标。按住 `⌘` 拖动图标可以调整位置。如果菜单栏空间不足或系统隐藏了图标，重新打开应用即可恢复窗口。

如果托盘创建失败，或 Linux 在关闭窗口时未检测到托盘宿主，关闭主窗口会退出客户端。GNOME 用户可启用支持 AppIndicator 和 StatusNotifierItem 的扩展。

## 连接已有节点

1. 点击「添加节点」或右上角的「＋」。
2. 填写名称和 [URL](#从-url-导入节点)，按回车或点击「添加」。也可以直接在主窗口粘贴 URL，再填写名称并按回车。
3. 点击节点旁的「连接」。检测成功后，点击窗口底部的地址复制 `127.0.0.1:65500`。在浏览器或应用中选择 SOCKS5，主机填 `127.0.0.1`，端口填 `65500`。如果改过端口，以窗口底部显示的值为准。
4. 点击其他节点旁的「切换」可更换节点。点击「断开」或退出客户端后，在使用代理的应用中关闭代理。

客户端只在本机启动一个 SOCKS5 代理，不会修改系统代理。可以在终端验证连接，改过端口或检测地址时同步替换命令中的值。

```sh
curl --noproxy "" --proxy socks5h://127.0.0.1:65500 --fail -i https://example.com/
```

## 管理节点

### 从 URL 导入节点

每次填写一个名称和一个 URL。名称为 1 到 100 个字符，以你填写的名称为准，忽略链接末尾的 `#` 标签。URL 默认隐藏，点击眼睛图标可核对。添加后节点保存在本机，点击「连接」才会启用。

**节点链接**包含账号和密码，客户端只在本机解析。将下列示例中的账号、密码和域名替换为服务端的实际值。账号和密码中的特殊字符需要 URL 编码。

```text
https://user:password@proxy.example.com:443
naive+quic://user:password@proxy.example.com:443
```

支持 `https://`、`quic://`、`naive+https://`、`naive+quic://` 和 `naive://`，其中 `naive://` 使用 HTTPS。端口默认为 `443`。节点链接不能带查询参数或额外路径。

**配置网址**是无用户名和密码的 HTTP 或 HTTPS 网址。点击「添加」后，客户端会直接下载一次配置，不保存网址，也不会定期刷新。建议使用 HTTPS。下载上限为 512 KiB，超时为 12 秒，最多跟随 3 次跳转到 HTTPS 地址。

配置网址可以返回 UTF-8 节点链接列表（每行一条）、列表的 Base64 编码、含单个 `proxy` 的客户端 JSON 或[服务端 `.env`](../../server/.env.example)。这些内容仅通过网址读取。多节点按顺序命名，例如填写「办公」后会得到「办公 1」「办公 2」。

每次最多导入 256 个节点。协议、地址、端口和用户名相同的节点会跳过，已有密码保持不变。若有无效节点，整批都不会写入。

### 修改与删除节点

先断开要修改的节点，点击行尾的「…」选择「编辑节点」。只改名称时，将 URL 留空即可保留原连接信息。要更换地址或凭据，填写指向单个节点的新 URL，再点击「保存」。

选择「删除节点」并确认后，客户端会从本机数据库删除该节点和密码，远端服务保持运行。

### 主窗口快捷键

| 操作 | macOS | Windows / Linux |
| --- | --- | --- |
| 添加节点 | `⌘ N` | `Ctrl+N` |
| 粘贴 URL 并打开添加窗口 | `⌘ V` | `Ctrl+V` |
| 按名称、地址、端口或协议搜索节点 | `⌘ F` | `Ctrl+F` |
| 关闭搜索 | `Esc` | `Esc` |
| 打开偏好设置 | `⌘ ,` | `Ctrl+,` |

## 端口与连接检测

断开连接后，打开齿轮菜单中的「偏好设置」，修改后点击「保存设置」。点击「恢复默认值」后也需保存。

- **SOCKS5** 默认端口为 `65500`，可选择 1 到 65535 之间未被占用且有权限监听的端口。
- **检测地址** 默认为 `https://example.com/`。可换成通过节点能够访问的 HTTP 或 HTTPS 地址，地址中不能包含用户名或密码。

连接时，客户端调用系统 `curl`，通过本机 SOCKS5 代理访问检测地址。建立连接限时 5 秒，整个请求限时 8 秒。点击耗时、「重试」或行尾「…」中的「检测连接」可以重新检测。

从 v0.1.12 起，节点旁的毫秒数表示请求就绪到收到首个响应字节的等待时间。客户端从同一次请求的 [curl 计时](https://curl.se/docs/manpage.html#time_starttransfer) 中计算 `time_starttransfer - time_pretransfer`。这个数值包含代理转发和检测网站处理请求的时间。使用默认 HTTPS 检测地址时，启动 curl、连接准备、TLS 握手和下载正文的时间都不计入。使用 HTTP 地址时，部分上游建连耗时也可能计入。

「运行日志」同时记录首字节等待时间和原有的检测总耗时。若系统 curl 无法提供有效的分段计时，节点旁会显示总耗时，日志会注明原因。对比其他客户端时，请使用相同的节点、协议、检测地址和计时方式。直接 ping 服务器测量的是另一段网络往返时间。

## 故障排查

齿轮菜单中的「运行日志」显示内核版本和最近 80 条事件。日志只保存在内存中，时间为 UTC。

| 现象 | 处理方法 |
| --- | --- |
| 内核不可用或连接按钮禁用 | 确认安装包附带可执行的 `naive`。本地开发时先运行 `pnpm core`。 |
| 无法下载节点配置 | 检查网址、有效期和本机网络。网址需直接返回配置内容，登录页面或网页正文无法导入。 |
| 监听失败 | 检查本机端口占用和权限，在「偏好设置」中更换端口。 |
| 检测失败或超时 | 确认系统可运行 `curl`，核对节点地址、协议、端口和凭据。若检测站点不可达或证书无效，更换检测地址。 |
| 已连接但应用无法访问 | 对照窗口底部检查应用的 SOCKS5 地址和端口。剪贴板不可用时可手动填写。 |
| 无法读取旧密码 | 允许客户端读取该节点的旧凭据后重试，或在「编辑节点」中重新填写节点 URL 并保存。 |
| 无法读写本地数据库或临时配置 | 检查应用数据目录的读写权限和磁盘空间。 |

## 本地数据与升级

从 v0.1.8 起，节点名称、服务器、端口、协议、用户名、密码和偏好设置都保存在本机 SQLite 数据库 `nodes.sqlite3`。添加、修改和连接已保存密码的节点都无需系统凭据库。

| 系统 | 数据库默认位置 |
| --- | --- |
| macOS | `~/Library/Application Support/io.github.v3g3t4ble-cn.easy-naive-proxy/nodes.sqlite3` |
| Windows | `%LOCALAPPDATA%\io.github.v3g3t4ble-cn.easy-naive-proxy\nodes.sqlite3` |
| Linux | `~/.local/share/io.github.v3g3t4ble-cn.easy-naive-proxy/nodes.sqlite3`，设置了 `XDG_DATA_HOME` 时以该目录为准 |

**旧版升级**会保留节点和偏好设置。首次连接尚未迁移的节点时，客户端会尝试从系统凭据库读取该节点的密码，成功写入数据库后就不再读取。macOS 可能弹出钥匙串授权提示，Linux 读取旧密码需要 Secret Service。也可以直接编辑节点并填写完整的节点 URL。旧版系统凭据库中的记录会保留，新版不会更新或删除它们。

**数据库内的密码是明文。** 在 macOS 和 Linux 上，客户端将数据目录和数据库权限分别设为 `0700` 和 `0600`。节点列表和运行日志中没有密码。启动内核时会短暂写入含凭据的私有配置文件，内核读取后立即移除。

备份前，先确认旧节点已经连接过或重新保存了密码，然后从托盘选择「退出」，再复制数据库。请妥善保护数据库和备份，避免公开分享。

## 本地开发

安装 [Tauri 2 所需的系统工具](https://v2.tauri.app/start/prerequisites/)、稳定版 Rust、Node.js 24 或更高版本、pnpm 11、curl 和 tar。打包时会读取仓库根目录的 `LICENSE`。

```sh
cd apps/desktop
pnpm install --frozen-lockfile
pnpm desktop
```

`pnpm desktop` 会先执行 `pnpm core`，从 [NaïveProxy v154.0.8037.49-5](https://github.com/klzgrad/naiveproxy/releases/tag/v154.0.8037.49-5) 下载与本机架构匹配的压缩包，校验 SHA-256 后将内核放在 `src-tauri/binaries/`，供 [Tauri 打包](https://v2.tauri.app/develop/sidecar/)。使用本机编译的内核时，改用 `NAIVE_BIN=/absolute/path/to/naive pnpm desktop`。单独运行 `pnpm dev` 只能看到前端，浏览器无法访问内核或系统凭据库。

在 `apps/desktop/` 下构建 macOS 应用，产物位于 `src-tauri/target/release/bundle/macos/`。

```sh
pnpm core
pnpm exec tauri build --bundles app
```

Windows 和 Linux 可在目标系统上使用 `pnpm package` 打包。编译 Linux 客户端还需要 D-Bus、GTK 3 和 WebKitGTK 4.1 的开发包。准备便携版时，将 `src-tauri/target/release/` 下的主程序、对应平台的内核以及仓库根目录的 `LICENSE` 放在同一目录。

## GitHub Actions 构建与发布

[Desktop builds](https://github.com/v3g3t4ble-cn/easy-naive-proxy/actions/workflows/desktop.yml) 使用四个构建环境，分别生成 macOS 通用包、Windows x64 包及 Linux x64 和 ARM64 包。每个平台都会运行前端测试、Rust 测试和本机 SOCKS5 转发测试。

- 推送桌面代码或工作流变更到 `main` 后，可在构建记录的 Artifacts 中下载各平台文件及校验值。单独修改本 README 不会触发构建。
- 手动构建时，选择 **Run workflow** 和 `main`。默认只构建，勾选 **Publish** 后，工作流会在四个平台测试通过、十个文件校验通过后创建版本标签并公开发布。
- 也可直接推送与桌面版本一致的 `v主版本.次版本.修订号` 标签触发发布。发布前同步更新 `package.json`、`src-tauri/tauri.conf.json`、`src-tauri/Cargo.toml` 和 `src-tauri/Cargo.lock`。工作流不会覆盖已发布的版本。

## 测试

准备内核后，在 macOS 或 Linux 从 `apps/desktop/` 下执行以下命令。测试会在本机回环地址启动临时服务，验证 SOCKS5 转发、错误凭据处理与切换失败恢复，并检查数据库持久化、旧版密码和偏好设置迁移。测试使用独立的临时数据库，不会读写系统中保存的密码。

```sh
pnpm test
pnpm build
cd src-tauri
cargo fmt --check
cargo clippy --release --all-targets -- -D warnings
NAIVE_TEST_BIN="$PWD/binaries/naive-$(rustc --print host-tuple)" cargo test --release -- --include-ignored
```
