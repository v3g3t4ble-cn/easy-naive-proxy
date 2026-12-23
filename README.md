# Easy Naive Proxy

Easy Naive Proxy 是基于 [NaïveProxy](https://github.com/klzgrad/naiveproxy) 的二次开发项目。桌面客户端通过本机 SOCKS5 代理接收请求，使用 Chromium 网络栈将流量转发到选定的上游节点。

命令行程序沿用上游名称 `naive`。如果你想修改代理逻辑，可以直接从 [src/net/tools/naive/](src/net/tools/naive/) 开始。

## 桌面客户端

前往 [GitHub Releases](https://github.com/v3g3t4ble-cn/easy-naive-proxy/releases/latest) 下载 macOS 通用版、Windows x64 版或 Linux x64 / ARM64 版。各平台的构建和校验结果可在 [Desktop builds](https://github.com/v3g3t4ble-cn/easy-naive-proxy/actions/workflows/desktop.yml) 查看。

桌面客户端支持管理多个 HTTPS / QUIC 节点。点击「添加节点」，填写名称和 [URL](apps/desktop/README.md#从-url-导入节点) 即可。也可以直接在主窗口粘贴 URL，再填写名称并按回车。连接后只启动一个 SOCKS5 代理，默认地址为 `127.0.0.1:65500`。客户端不会改动系统代理设置。

节点和偏好设置保存在本机 SQLite 数据库 `nodes.sqlite3`。数据库包含明文密码，请妥善保管备份。文件位置和旧节点迁移方法见[本地数据与升级](apps/desktop/README.md#本地数据与升级)。

在 macOS 菜单栏、Windows 系统托盘或支持托盘的 Linux 桌面中，可以直接连接、切换和断开节点。主窗口大小固定。托盘可用时，关闭窗口会保留当前连接，选择「退出」才会停止客户端。macOS 关窗后可从右上角菜单栏的 N 图标恢复窗口。安装步骤、操作方法、快捷键和排障说明见 [桌面客户端 README](apps/desktop/README.md)。

## Android VPN 客户端

[Easy Naive Android](apps/android/README.md) 是独立的 VPN 应用，支持 Android 10 及以上的 ARM64 和 x86_64 设备。从 [Android 预览版发布页](https://github.com/v3g3t4ble-cn/easy-naive-proxy/releases?q=Android) 下载 APK。填写名称和节点 URL，点击电源按钮并允许系统 VPN 请求即可连接。应用可以在后台运行，通知栏提供断开按钮。

默认代理全部应用，也可以在首页右上角设置[按应用代理](apps/android/README.md#按应用代理)。首页和通知栏显示实时上下行速度，首页另有本次连接和各节点的[累计流量](apps/android/README.md#流量统计)。支持 HTTPS / QUIC 上游和 TCP 转发，普通 UDP 流量无法通过代理。[安装、构建和使用说明](apps/android/README.md) 包含节点格式、权限和网络限制。

## 从源码构建

以下命令适用于 macOS 和 x86_64 Linux 本机编译。首次运行需要联网下载 Clang、GN 和 PGO 配置文件。

- **macOS** 需要 Xcode、Python 3、setuptools 和 Ninja。使用 Homebrew 时可运行 `brew install ninja ccache`。
- **Ubuntu** 可运行 `sudo apt install build-essential python3 curl unzip xz-utils ninja-build pkg-config ccache openssl`。

```sh
git clone https://github.com/v3g3t4ble-cn/easy-naive-proxy.git
cd easy-naive-proxy/src
./get-clang.sh
./build.sh
./out/Release/naive --version
```

看到版本号即表示程序可以启动。后续命令都在 `src/` 目录下执行。Windows、Android 和 OpenWrt 的构建参数见 [构建工作流](.github/workflows/build.yml)。

## 在本机试运行

没有上游代理也可以验证本地转发。先启动一个仅监听本机的 SOCKS5 代理。

```sh
./out/Release/naive --listen=socks://127.0.0.1:65500
```

另开一个终端，通过这个端口请求示例网站。

```sh
curl --noproxy "" --proxy socks5h://127.0.0.1:65500 -I https://example.com
```

收到 HTTP 响应头说明请求已通过本地代理。此时 `naive` 直接连接目标网站。按 `Ctrl+C` 停止代理，释放端口后再运行下面的示例或测试。

## 连接上游代理

如果已有支持 CONNECT 的 HTTPS 代理，将以下配置保存到仓库外的 `~/easy-naive-proxy.json`，并替换示例中的用户名、密码和域名。仓库内的 [config.json](src/config.json) 会随程序打包，请勿在其中填写真实凭据。

```json
{
  "listen": ["socks://127.0.0.1:65500"],
  "proxy": "https://user:password@proxy.example.com"
}
```

```sh
./out/Release/naive "$HOME/easy-naive-proxy.json"
```

将应用的 SOCKS5 代理设为 `127.0.0.1:65500`。如果服务端支持 HTTP/3，可以把 `proxy` 的协议改为 `quic://`。

不带参数启动时，程序读取当前工作目录下的 `config.json`。完整参数见 [USAGE.txt](USAGE.txt)。

## Docker 服务端

服务端镜像 `ghcr.io/v3g3t4ble-cn/easy-naive-proxy:latest` 支持 Linux AMD64 和 ARM64，内置 Caddy 和 Naïve forwardproxy。普通浏览器访问同一域名会打开[「山外」影集](server/site/index.html)。[服务端部署说明](server/README.md) 包含 GHCR 登录与拉取、离线导入、源码构建、域名配置和客户端连接步骤。

## 二次开发

| 想修改的功能 | 代码入口 |
| --- | --- |
| 程序启动与监听端口 | [naive_proxy_bin.cc](src/net/tools/naive/naive_proxy_bin.cc) |
| 命令行和 JSON 配置解析 | [naive_command_line.cc](src/net/tools/naive/naive_command_line.cc)、[naive_config.cc](src/net/tools/naive/naive_config.cc) |
| Android VPN 与节点管理 | [apps/android](apps/android/) |
| 客户端连接与数据转发 | [naive_proxy.cc](src/net/tools/naive/naive_proxy.cc)、[naive_connection.cc](src/net/tools/naive/naive_connection.cc) |
| SOCKS5 和 HTTP 握手 | [socks5_server_socket.cc](src/net/tools/naive/socks5_server_socket.cc)、[http_proxy_server_socket.cc](src/net/tools/naive/http_proxy_server_socket.cc) |
| 配置、认证和代理链的集成测试 | [tests/basic.py](tests/basic.py) |

`./build.sh` 会清空对应的构建目录。首次构建成功后，修改 C++ 代码可以直接用 Ninja 增量编译，再运行本地 HTTP 和 HTTPS 集成测试。测试需要 `curl`、`openssl` 和空闲的 1080 端口。

```sh
ninja -C out/Release naive
../tests/basic.sh out/Release/naive
```

需要调试时运行 `./build.sh debug`，生成的程序位于 `out/Debug/naive`。

## 上游与许可

本项目基于 [klzgrad/naiveproxy](https://github.com/klzgrad/naiveproxy)，当前使用的 Chromium 版本见 [CHROMIUM_VERSION](CHROMIUM_VERSION)。上游在切换 Chromium 版本时会重建 `master` 的提交历史，升级时建议按[稳定版本标签](https://github.com/klzgrad/naiveproxy/releases)核对变更。

项目沿用上游的 [BSD 三条款许可证](LICENSE)。第三方组件的许可见各自目录。
