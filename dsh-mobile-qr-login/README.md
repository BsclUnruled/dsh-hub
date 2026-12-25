# dsh-mobile-qr-login

轻量 DSH 手机扫码登录插件：**二维码 + 内置 Tailscale 反代**二合一。

在 **插件（Plugins）→ `dsh-mobile-qr-login`** 详情/配置页显示登录二维码（只出现在本插件页，不占全局设置）。`0.2.0` 起内置 HTTP / WebSocket 反向代理：

- DSH 后端继续保持默认 `127.0.0.1` 回环监听（桌面版随机端口也不用改），插件自动监听本机 **Tailscale IPv4**（默认端口 `3081`），转发到 DSH 回环端口并自动改写 `Host`、`Origin`、`Location` 与 Cookie 属性，天然通过 DSH 的信任围栏，手机浏览器与 App 的 WebSocket 也能正常连通。
- 二维码默认就是反代地址 `http://<Tailscale-IP>:<端口>/?token=...`，手机扫完即用。
- **`0.2.1` 起修复桌面版重启掉登录**：反代在连接真实随机上游端口的同时，把写给上游的 `Host`/`Origin` 固定为回环地址 `127.0.0.1:<authorityPort>`（默认 `3081`），使上游算出的 Cookie authority 与 Cookie 名跨重启恒定。配合 DSH 本身落盘持久的签名密钥与登录账本，手机 Cookie 在重启 AppImage 后仍然有效（升级后需重新登录最后一次）。
- token 接口 `GET /api/mobile-qr/token` 受 DSH 登录鉴权保护（未登录返回 `401`）；二维码在浏览器本地离线生成 SVG，不外传 token。

## 安装

尚未发布到 npm 期间，推荐用 GitHub Release 的 `.tgz` 包直装：

```sh
# dsh web 用户（直接给 Release 资产链接，或先下载到本地再填路径）：
dsh plugin --profile web add https://github.com/BsclUnruled/dsh-hub/releases/download/plugin-v0.4.2/dsh-mobile-qr-login-0.4.2.tgz

# 本地 tgz 安装：
dsh plugin --profile web add ./dsh-mobile-qr-login-0.4.2.tgz
# 没有全局 dsh 时用 npx -y @deepseek-ai/dsh plugin ... 代替
```

- **桌面版 App 用户**：普通终端的 `dsh plugin --profile desktop ...` 会被官方 CLI 拒绝。可在桌面版 **插件市场** 安装（发布后），或用桌面载体官方入口 `runCli({ manageDesktopProfile: true })` 安装，具体可复制命令见 `AGENT-TAILSCALE-SETUP.md` 第 3 节。
- 若后续发布到 npm，也可直接 `dsh plugin --profile web add dsh-mobile-qr-login`。
- 手动离线源码安装也可用本目录源码执行 `npm pack` 生成 `.tgz` 后按上面方式安装（不建议手动软链接）。

安装后**重启对应的 DSH 实例**（`dsh web` 或桌面 App），打开 **插件 → `dsh-mobile-qr-login`** 即可看到二维码和绿色「内置反代运行中」状态。

手机端：
- **DSH 客户端 App**：服务器地址填卡片上显示的 `http://<Tailscale-IP>:<端口>`（注意手机和电脑要在同一 tailnet），然后扫码登录。
- **手机浏览器**：直接扫码，或在同一 Tailscale 网络下打开二维码链接。

## 配置项（可选）

默认无需任何配置。如需修改，在对应 profile 的 `cordis.patch.yml` 中覆盖该行的 `config`（改完重启 DSH 生效）：

```yaml
- id: mobile-qr-login
  config:
    listenHost: 100.x.x.x    # 可选，默认自动执行 tailscale ip -4 探测（探测不到才回退 127.0.0.1）
    listenPort: 3081         # 可选，反代监听端口；若与已有服务冲突可改成 3088 等
    # authorityPort: 3081    # 可选，反代写给上游的 Host 头端口（默认 3081，固定不变，使 Cookie 跨桌面版随机端口重启继续有效）
    # authorityHost: 127.0.0.1 # 可选，上游 Host 头的主机名（须保持回环地址以通过 Host 信任围栏）
    # baseUrl: http://...    # 可选，显式指定二维码对外前缀（如外层另有域名/HTTPS 反代）
    # proxy: false           # 可选，关闭内置反代，退化为纯二维码插件（二维码回退为当前浏览器 Host）
```

## 交给别人的电脑自动配置

如果你要让另一台电脑上的 AI Agent 自动完成 Tailscale 安装登录、插件安装与验收，直接把本包内的 **[`AGENT-TAILSCALE-SETUP.md`](./AGENT-TAILSCALE-SETUP.md)** 交给那个 Agent 阅读执行即可（支持 Linux / macOS / Windows，含防自杀重启提醒与安全红线）。

## 卸载

```sh
dsh plugin --profile web remove dsh-mobile-qr-login
# 或 --profile desktop
```

并重启对应 DSH 实例即可。

## 许可证与第三方 / 商标声明

- 本插件代码以 **MIT License** 发布（见 [`LICENSE`](./LICENSE)）。
- 浏览器端二维码编码算法改编自 MIT 许可的 Nayuki QR Code generator（https://www.nayuki.io/page/qr-code-generator-library），其版权与 MIT 许可全文已一并收录在 `LICENSE` 的 Third-Party Notices 部分。
- **Tailscale 相关声明**：本插件为独立编写的第三方插件，不包含 Tailscale 的源码（仅调用公开命令行 `tailscale ip -4` 获取地址并使用标准 HTTP/TCP 协议转发），与 Tailscale Inc. 无隶属、赞助或背书关系。Tailscale 是 Tailscale Inc. 的注册商标。

- **`0.4.0` 文件下载与免登录合一**：在保留 `0.2.1` 固定上游 authority 跨重启免登录的基础上，新增 `/api/mobile-qr/download` 流式下载路由（经 `ctx.fs` 读取执行环境文件，`Content-Disposition` 带 UTF-8 原文件名）以及预览面板顶部下载按钮与「无法预览」页下载按钮。需搭配含文件下载桥的 DSH Hub APK（`build-15` 起）获得原生落盘到 `Download/` 目录与全局下载链接拦截体验。


## 0.4.2 说明（公开通用）：修复桌面 AppImage 远程「新建会话」弹电脑原生选目录窗口

- **症状**：官方桌面 AppImage（`desktop` profile）监听 `127.0.0.1` 回环时，内置自适应目录选择器（`dsh-host-directory-picker-auto`）会判为 `native`，导致手机远程点「新建会话」在**电脑物理屏幕上**弹出 `zenity` 选目录窗口，手机端无反应。
- **零自研控件方案**：插件通过自带 bundle 补丁 `cordis.patch.yml` 在 `connection.trustedHosts` 中动态追加一个非回环项，让官方自适应选择器自动选用 **DSH 官方原生的 `browse` 网页目录选择控件**。不画任何自研界面，也不手改用户的配置文件。
- **随插件开关/卸载自动清理**：
  - 在插件管理中**禁用/关闭** `dsh-mobile-qr-login`（自身条目变为 `disabled: true`）后，补丁表达式检测到自身被禁用，**自动停止追加参数**，`trustedHosts` 恢复原值；
  - **卸载/移除**插件 bundle 后，整个补丁文件不再参与配置合成，连表达式本身都不留痕。
  - （配置在 DSH 启动/加载时求值，因此生效与还原均在下次重启或重新加载配置时体现。）
- 保留此前全部能力：扫码登录、Tailscale 内置反代、固定上游 authority 跨重启 Cookie 免登录、`/api/mobile-qr/download` 流式下载（`no-transform` 避免文本 gzip 挂起）与预览下载图标。
