# Docker 服务端

同一个域名提供两项服务。浏览器打开「山外」自然影像手记，NaïveProxy 客户端通过认证后使用 HTTPS 或 QUIC 隧道。服务端使用 [Caddy 2.11.9](https://hub.docker.com/_/caddy) 和 [Naïve forwardproxy](https://github.com/klzgrad/forwardproxy/tree/e747854e78743dba85c039b38ed185fb11d93667)，单独构建，不需要 Chromium 源码。

## 1. 准备服务器

使用 Linux、Docker Engine 和支持[环境变量来源的 secrets](https://docs.docker.com/reference/compose-file/secrets/) 的 Docker Compose 插件。以下命令在包含 [compose.yaml](compose.yaml) 的 `server/` 目录运行。

- 将你管理的域名的 A 记录指向服务器公网地址。如果有 AAAA 记录，确认 IPv6 也能到达这台服务器。
- 确保 TCP 80、443 可用并放行。QUIC 还需要 UDP 443。流量直接到达容器，由 [Caddy 自动申请和续期证书](https://caddyserver.com/docs/automatic-https)。
- 如果服务器已有占用这些端口的 Web 服务，请先确认部署方案，避免中断已有服务。

## 2. 设置域名与凭据

首次部署时，将下面的 `notes.example.com` 换成自己的域名后执行。命令将生成 48 位随机十六进制密码，并拒绝覆盖已有的 `.env`。

```sh
(
  set -eC
  umask 077
  password=$(openssl rand -hex 24)
  printf 'NAIVE_DOMAIN=%s\nNAIVE_USER=reader\nNAIVE_PASSWORD=%s\n' \
    notes.example.com "$password" > .env
)
```

也可以按 [.env.example](.env.example) 手动配置。域名不含协议、路径或端口。用户名和密码只用英文字母、数字和 `._~-`，密码至少 16 位。请妥善保管 `.env`，它含有明文密码。Compose 将密码作为文件提供给容器，构建上下文排除了 `.env`。不要将凭据写入网页或仓库里的示例配置。

## 3. 选择一种启动方式

### 从 GitHub Container Registry 拉取

[本项目的 GHCR 镜像](https://github.com/users/v3g3t4ble-cn/packages/container/package/easy-naive-proxy) 支持 Linux AMD64 和 ARM64，可直接拉取。在上一步生成的 `.env` 中增加一行。

```dotenv
NAIVE_IMAGE=ghcr.io/v3g3t4ble-cn/easy-naive-proxy:latest
```

启动或更新时执行以下命令，无需在服务器上编译。

```sh
docker compose pull server
docker compose up -d --no-build --pull never
```

如果改用私有包，先运行 `docker login ghcr.io -u YOUR_GITHUB_USERNAME`，在密码提示处输入具有 `read:packages` 权限的个人访问令牌（classic）。参见 [GitHub 的容器仓库认证说明](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry#authenticating-to-the-container-registry)。

[发布工作流](../.github/workflows/server-ghcr.yml) 在 `main` 上的服务端文件（不含本说明）或工作流本身发生变化时运行，也可在 GitHub Actions 中手动触发。工作流用仓库的 `GITHUB_TOKEN` 发布 `sha-<完整提交号>`，从 GHCR 拉回两种架构的镜像，分别通过测试后才更新 `latest`。要固定部署版本，可把 `:latest` 换成工作流摘要里的 `@sha256:…`。

### 导入已构建的镜像

导入压缩包和从源码构建时，均请取消设置 `NAIVE_IMAGE`，让 Compose 使用本地标签。将对应架构的镜像压缩包复制到当前目录。用 `uname -m` 检查架构，`x86_64` 对应 `amd64`，`aarch64` 对应 `arm64`。以 AMD64 为例，ARM64 请替换文件名。

```sh
docker load -i easy-naive-server-linux-amd64.tar.gz
docker compose up -d --no-build --pull never
```

### 从源码构建

```sh
docker compose up -d --build
```

镜像名为 `easy-naive-server:local`。首次构建需要访问容器镜像仓库和 Go 模块源。单独构建可运行 `docker build -t easy-naive-server:local .`。

## 4. 验证服务

```sh
docker compose ps
docker compose logs --tail=60 server
curl -I https://notes.example.com/
```

健康检查确认容器内 TCP 443 正在监听。证书签发完成后，浏览器应能打开影集，首页应返回 HTTP 200。若证书申请失败，请核对 DNS、端口转发和 Caddy 日志。

使用[桌面客户端](../apps/desktop/README.md#从-url-导入节点)时，点击「添加节点」，填写名称和 URL，例如 `https://reader:YOUR_PASSWORD@notes.example.com`。请使用 `.env` 中实际的用户名、密码和域名。

使用命令行客户端时，将以下 JSON 保存到仓库外的私有文件中，将用户名、密码、域名替换为 `.env` 中的实际值。使用 QUIC 时把 `https://` 改成 `quic://`。

```json
{
  "listen": "socks://127.0.0.1:65500",
  "proxy": "https://reader:YOUR_PASSWORD@notes.example.com"
}
```

用 `naive /path/to/client.json` 启动客户端，再从另一个终端执行以下命令，确认能通过代理收到目标网站的实际响应。

```sh
curl --noproxy "" --proxy socks5h://127.0.0.1:65500 -I https://example.com/
```

## 多设备与多账号

同一个账号可以在多台设备上同时使用，没有设备数限制。建议给每台设备单独的账号，设备丢失时只需撤销对应账号。在 `.env` 中增加一行，用逗号分隔多个 `用户名:密码`。

```dotenv
NAIVE_EXTRA_USERS=phone:PASSWORD_1,laptop:PASSWORD_2
```

字符和长度要求与主账号相同，用户名不能重复。可用 `openssl rand -hex 24` 生成密码。增删账号后运行以下命令生效，现有连接会短暂中断。

```sh
docker compose up -d --force-recreate --no-build --pull never
```

各账号的权限相同，不限速，也不统计流量。附加账号以环境变量传入容器，有 Docker 权限的用户可以通过 `docker inspect` 看到。

## 传输速度

镜像通过 [caddy-transport-limits.patch](patches/caddy-transport-limits.patch) 调整了两项 Caddy 没有开放配置的限制。

| 限制 | 默认值 | 本镜像 | 影响 |
| --- | --- | --- | --- |
| HTTP/2 上传窗口（单流 / 单连接） | 1 MiB / 1 MiB | 8 MiB / 16 MiB | 往返延迟 200 ms 时，默认值将上传限制在约 40 Mbps |
| QUIC 并发流（单客户端） | 100 | 512 | 每个 TCP 连接占用一个流，超出后新连接会一直等待 |

这些数值会在连接建立时告知对方，因此与原版 Caddy 有可识别的差异。更大的窗口也会增加慢速连接占用的内存。如果更看重与原版一致，可删除 Dockerfile 中的 `git apply` 步骤后自行构建。

[compose.yaml](compose.yaml) 调高了容器内的 TCP 缓冲上限。以下设置属于宿主机，需要手动执行。BBR 在有丢包的长距离线路上通常比默认的 CUBIC 更快，但只影响 HTTPS 节点的下载和服务器访问目标网站的流量。UDP 缓冲用于 QUIC 节点。

```sh
printf '%s\n' tcp_bbr | sudo tee /etc/modules-load.d/easy-naive.conf
sudo modprobe tcp_bbr
printf '%s\n' \
  'net.core.default_qdisc = fq' \
  'net.ipv4.tcp_congestion_control = bbr' \
  'net.core.rmem_max = 7500000' \
  'net.core.wmem_max = 7500000' | sudo tee /etc/sysctl.d/90-easy-naive.conf
sudo sysctl --system
docker compose up -d --force-recreate --no-build --pull never
```

新建的容器会继承宿主机的拥塞控制算法。执行 `docker compose exec server cat /proc/sys/net/ipv4/tcp_congestion_control`，应显示 `bbr`。

线路丢包明显时优先使用 HTTPS 节点配合 BBR，QUIC 的服务端实现不使用 BBR。运营商对 UDP 限速时也应使用 HTTPS 节点。

## 运维和定制

- [Caddyfile](Caddyfile) 只允许认证后的 CONNECT 请求访问目标 TCP 80、443。规则限制了回环、常见私网、链路本地及共享地址。需要访问其他公开服务端口时可调整 `ports` 列表并重建镜像。云环境还应按需设置出站防火墙规则。
- 证书和密钥保存在名为 `data` 的 Compose 卷中。使用 `docker compose down` 停止服务并保留数据，避免使用会删除卷的 `-v`。
- 修改密码后运行 `docker compose up -d --force-recreate --no-build --pull never`，同步更新客户端配置。仅重启进程不会重新创建 secret。
- [site/](site/) 包含三篇手记、生成的风景图、样式和交互脚本。可直接打开 [index.html](site/index.html) 预览。使用本地构建时，修改后运行 `docker compose up -d --build`。
- [test.sh](test.sh) 用随机凭据和本地证书测试镜像。先构建或导入镜像，然后执行 `./test.sh`。只在回环地址映射随机端口，需要 Docker、OpenSSL 和支持 HTTPS 代理的 curl。它检查页面、静态资源、敏感路径、多账号认证和无效配置，结束后移除测试容器和临时卷。

[上游服务端配置说明](https://github.com/klzgrad/naiveproxy#server-setup) 介绍了服务端插件和客户端之间的关系。
