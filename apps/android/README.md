# Easy Naive Android

独立的 Android VPN 客户端，支持 Android 10 及以上的 ARM64 和 x86_64 设备。应用自带 NaïveProxy 内核，使用 Android 的 [VpnService](https://developer.android.com/develop/connectivity/vpn) 接管流量，无需 root 或额外安装插件。仓库原有的 [SagerNet 插件](../../apk/) 仍可单独构建。

## 安装预览版

在 [GitHub Releases](https://github.com/v3g3t4ble-cn/easy-naive-proxy/releases?q=Android) 下载 `Easy-Naive-版本号-preview.apk`。同一发布页的 `SHA256SUMS` 可用于校验下载文件。

每次云端构建使用临时测试签名，可能无法覆盖安装其他构建。卸载旧版会清除节点，请先保留原始 URL。

## 连接

1. 打开 Easy Naive，点「＋」，输入名称和 URL，保存。
2. 选择节点，点电源按钮。首次使用时允许系统 VPN 请求。允许通知后可以从通知栏断开连接。
3. 显示「VPN 已开启」后即可切换到其他应用。再次点击电源按钮即可断开。切换、编辑或删除节点前请先断开。

点节点右侧的「⋮」可以编辑或删除。编辑时留空 URL 会保留原连接信息。一次只能编辑一个节点。

## 按应用代理

默认使用「全部应用」。要让部分应用走代理，先断开 VPN，点击首页右上角的「全部应用」，开启「仅代理选中应用」。按应用名称或包名搜索，勾选一个或多个应用，点击「保存」后连接。选中的应用走当前节点，其他应用通过系统网络直连。

右上角会显示已选数量。再次点击可以修改名单。关闭「仅代理选中应用」并保存即可恢复全局模式，原来的勾选会保留。设置仅存于本机，对所有节点生效。

列表显示当前用户下有启动图标的应用，排除本客户端。Android 按应用 UID 分流，共用同一 UID 的应用会一起生效。如果选中的应用全部卸载或停用，下次连接时会提示重新选择，不会自动切换为全局模式。

## 流量统计

连接后，首页和 VPN 通知会显示下载、上传速度，约每秒更新一次。首页的「本次」从当前连接开始计算，「累计」按节点保存在本机。断开后切换节点即可查看各自的累计用量。点节点右侧「⋮」中的「清零流量」并确认，可清除该节点的统计。

统计取自设备上的 VPN 接口，包含 IP 包头和 DNS 请求，按 1024 进位。未选中应用的直连流量不计入。上游加密产生的额外流量也不在统计范围内，读数可能与运营商账单不同。

有流量变化时，客户端每 30 秒保存一次累计值，正常断开时再保存一次。若系统强制结束进程，最近一次保存后的流量可能丢失。改名或编辑节点会保留统计，删除节点会同时删除统计。升级前的用量无法追溯。

## 节点 URL

支持以下直链。端口默认是 443，账号和密码中的特殊字符需要按 URL 规则编码，例如用 %40 表示 @。

~~~text
naive+https://user:password@proxy.example.com:443
naive+quic://user:password@proxy.example.com:443
~~~

也可使用 naive://、https://、quic:// 前缀。带账号密码的链接只在本地解析。

不含账号密码的 HTTPS 地址会作为订阅下载。支持一行一个节点的文本、Base64 列表、含单个 proxy 字段的 JSON 和[服务端](../../server/README.md)的环境变量配置。订阅最多 512 KiB、256 个节点，只允许同源 HTTPS 重定向。导入时读取一次，之后不会自动刷新。请只使用可信来源，避免公开包含凭据的链接。

## 连接范围与数据

- VPN 接管代理范围内应用的 IPv4 和 IPv6 默认路由。客户端自身通过系统网络连接上游，避免流量循环。启动时仅在 127.0.0.1:65500 监听 SOCKS5，每次连接随机生成本机认证凭据。
- **只转发 TCP。** QUIC 选项控制客户端到上游之间的传输方式。普通 UDP 无法通过代理，依赖 UDP 的通话、游戏等可能不可用。
- 系统 DNS 请求由本机 MapDNS 映射到 198.18.0.0/15，建立连接时将原始域名交给上游解析。使用独立加密 DNS 的应用可能自行解析域名。
- 「VPN 已开启」表示本地 VPN 接口和代理正在运行。应用不会向第三方测速网站发送探测请求。断开、系统撤销授权或内核退出后会释放 VPN，系统可能恢复直连。当前没有断网保护或开机自动连接功能。
- 节点保存在应用私有的 SQLite 数据库 nodes.db。名称、协议和地址可直接读取，完整连接 URL 使用 Android Keystore 密钥和 AES-GCM 加密。卸载或清除应用数据后需要重新导入。程序不保存访问日志。

## 构建

需要 JDK 17 或 21、Android SDK Platform 36、Build Tools 36.0.0、Python 3 和 curl。设置 JAVA_HOME 和 ANDROID_HOME，在仓库根目录运行以下命令。

~~~sh
cd apps/android
../../apk/gradlew -p . :app:assemblePreview :app:testDebugUnitTest :app:lintDebug
~~~

预览版位于 `app/build/outputs/apk/preview/app-preview.apk`，包名为 cn.easynaive.vpn.preview，使用本地测试签名，关闭调试。需要正式发行时运行以下命令，用自己的发行密钥签名生成的 APK。

~~~sh
../../apk/gradlew -p . :app:assembleRelease
~~~

正式版包名为 cn.easynaive.vpn，未签名文件位于 `app/build/outputs/apk/release/app-release-unsigned.apk`。两个版本的本地数据相互独立。

构建会运行 [prepare-core.py](scripts/prepare-core.py)，下载并校验 [NaïveProxy v154.0.8037.49-5](https://github.com/klzgrad/naiveproxy/releases/tag/v154.0.8037.49-5) 和 [hev-socks5-tunnel 2.21.0](https://github.com/heiher/hev-socks5-tunnel/releases/tag/2.21.0)。脚本校验 SHA-256、目标架构和 16 KB 段对齐，复用已通过校验的本地文件。[第三方许可](licenses/) 随 APK 一起分发。

## 通过 GitHub Actions 发布

推送 Android 源码到 main 会触发 [Android builds](https://github.com/v3g3t4ble-cn/easy-naive-proxy/actions/workflows/android.yml)。维护者可在 [Publish Android preview](https://github.com/v3g3t4ble-cn/easy-naive-proxy/actions/workflows/android-release.yml) 选择 main，填写成功构建的 URL 中 `/runs/` 后的数字。工作流校验原始 APK 的摘要和签名，按构建提交创建独立的 Android 预发布，保留桌面版 Latest。发布新版前请更新 `app/build.gradle` 中的版本号和版本代码，已有标签不会被覆盖。
