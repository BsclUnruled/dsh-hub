# dsh-mobile-qr-login

轻量 DSH 手机扫码登录插件：**二维码 + 内置 Tailscale 反代 + 文件预览下载**三合一。

在 **插件（Plugins）→ `dsh-mobile-qr-login`** 详情/配置页显示登录二维码（只出现在本插件页，不占全局设置）。`0.2.0` 起内置 HTTP / WebSocket 反向代理，`0.3.0` 起支持文件预览一键下载：

- DSH 后端继续保持默认 `127.0.0.1` 回环监听（桌面版随机端口也不用改），插件自动监听本机 **Tailscale IPv4**（默认端口 `3081`），转发到 DSH 回环端口并自动改写 `Host`、`Origin`、`Location` 与 Cookie 属性，天然通过 DSH 的信任围栏，手机浏览器与 App 的 WebSocket 也能正常连通。
- 二维码默认就是反代地址 `http://<Tailscale-IP>:<端口>/?token=...`，手机扫完即用。
- token 接口 `GET /api/mobile-qr/token` 受 DSH 登录鉴权保护（未登录返回 `401`）；二维码在浏览器本地离线生成 SVG，不外传 token。
- **文件预览下载**：在文件预览面板头部原生工具按钮旁添加一个纯下载图标按钮（与原生 28×28 `.tool` 按钮同款尺寸与配色）。`0.3.1` 起点击行为对齐官方 `dsh-client-ui-file-actions` 模式（优先调用 `fileActions.save(source, 'download')`，读取原字节成 Blob 后以带原文件名的 `<a download>` 触发下载，Blob URL 生命周期与官方一致；没有该服务时按同流程回退），兼容 DSH-hub App 的原生 Blob 下载桥。`0.3.2` 起下载接口改用 DSH 官方执行环境文件系统抽象 `ctx.fs`（`resolve`/`stat`/`readByteRange`）解析路径并按 1MB 窗口流式发送，不再用 Node 裸路径读取（避免执行环境路径与本机路径不一致导致 404），无 50MB 图片上限且大文件不占内存，错误响应附带明确错误码。`0.3.3` 起前端点击改为 `window.location.assign` 请求下载接口（不带 `<a download>` 属性），保留服务端 `Content-Disposition` 里的原始文件名（含中文），在 DSH-hub `build-11` 上直接触发原生 HTTP 下载。

## 安装

尚未发布到 npm 期间，推荐用 GitHub Release 的 `.tgz` 包直装：

```sh
# dsh web 用户（直接给 Release 资产链接，或先下载到本地再填路径）：
dsh plugin --profile web add https://github.com/BsclUnruled/dsh-hub/releases/download/plugin-v0.3.3/dsh-mobile-qr-login-0.3.3.tgz

# 本地 tgz 安装：
dsh plugin --profile web add ./dsh-mobile-qr-login-0.3.3.tgz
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
