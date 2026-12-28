# dsh-mobile-qr-login

面向 DSH（DeepSeek Harness）的轻量远程访问增强插件：**扫码登录 + 安全反向代理（HTTP / WebSocket）+ 邮箱验证码安全外门 + Cloudflare 隧道托管 + 流式文件下载 + 官方网页选目录联动**。

> 📖 **完整安装与配置指引请阅读 [`INSTALL.md`](./INSTALL.md)**（含命名隧道从零配置、SMTP 授权码获取、App 连接步骤与故障恢复）。

## 核心能力

1. **扫码登录与跨重启免登录**
   - 在插件详情页显示登录二维码（含官方 `token` 登录参数）。
   - 反代发往 DSH 的 `Host` 固定为回环 `127.0.0.1:<authorityPort>`（默认 `3081`），使 Cookie authority 跨 DSH 重启与跨外部代理域名保持一致；App 扫码仅提取 `token` 用当前代理域名登录，可跨域名平移 Cookie。
2. **邮箱验证码安全外门（可选，默认关闭）**
   - 设置页只需填一个机主邮箱 `email`，即可开启邮箱验证码验证（验证码和域名上线邮件都发往该邮箱）。
   - 门位于反代最前端（HTTP 与 WebSocket 均校验）：未通过验证的请求一律由代理直接拦截，**绝不转发给 DSH**；即便 SMTP 配置异常也是**失败关闭**（拒绝转发），不会敞开门户。
   - 纯 HTML 表单、零 JavaScript、同源不跨域跳转（天然兼容只放行当前域名的 App WebView），支持手机数字键盘与验证码自动填充、深色模式。
   - 安全规则：6 位码 10 分钟有效、单次使用作废、错 5 次作废；基于 `rate-limiter-flexible` 的发信/验码限流；收件邮箱由机主本地指定（页面只显示打码地址，访客不能指定收件人）；登录态 Cookie 为 `HttpOnly + SameSite=Strict` 的 HMAC-SHA256 签名令牌（绑定单次 DSH 运行）。
   - 设置修改（邮箱、开关、授权码）**保存即热生效，无需重启 DSH**；授权码只保存在本机私有文件（0600），接口永不返回明文。
3. **Cloudflare 隧道托管（命名隧道 / 临时隧道）**
   - 设置页提供可选的 `domain` 字段：**填写固定域名时进入命名隧道模式**（固定子域名永久不变，绕开匿名 `trycloudflare.com` 的 429 限流）；留空则保留匿名临时隧道逻辑。
   - 插件自己负责拉起 `cloudflared` 子进程、生成 ingress 配置、429/掉线退避重拉、首连成功后向机主邮箱发送域名上线通知（仅域名，不含任何 token/Cookie），并在插件停用/卸载时干净终止子进程。
4. **代理安全加固（多轮红队对抗后版本）**
   - 代理内一律关闭匿名 `/pairing`（兼容绝对 URI、`//host/...`、多重编码、点段等解析差异）；本地电脑直连 DSH 本机端口不受影响。
   - Origin / `Sec-Fetch-Site` 跨站校验通过后才改写上游 `Host` / `Origin`；跨站一律 403，不洗白请求头。
   - 外部 HTTPS（依据本地回环可信反代的 `X-Forwarded-Proto` / `CF-Visitor`）下为上游 Cookie 补 `Secure`、改写 `Location` 为 `https://`；非回环连接拒绝伪造这些头。`CF-Connecting-IP` 仅对回环反代连接采信。
   - 统一在途并发上限 + 单 IP 并发子上限 + 请求体接收超时；客户端秒断连时同步销毁上游连接防泄漏；HTML 响应补 `X-Frame-Options: DENY` 与 `frame-ancestors 'none'`（保留原 CSP 策略）。
5. **流式文件下载与官方网页选目录**
   - 保留 `/api/mobile-qr/token` 与 `/api/mobile-qr/download`（流式、`no-transform`、UTF-8 文件名，默认要求登录 `auth: 'required'`）。
   - 启用时通过 `cordis.patch.yml` 临时向 `connection.trustedHosts` 注入标记，使官方目录选择器走安全的网页版 `browse` 后端；禁用/卸载插件自动还原，无残留。

## 一键快速上手（详细步骤见 INSTALL.md）

1. 安装 Release 的 `.tgz` 包并重启 DSH 加载插件。
2. 装好 `cloudflared`，执行 `cloudflared tunnel login`、`cloudflared tunnel create my-dsh`、`cloudflared tunnel route dns my-dsh dsh.你的域名`。
3. 打开「插件 → dsh-mobile-qr-login」详情页：填 `email` 与 `domain`（`dsh.你的域名`），在高级设置里填隧道 UUID、凭证 JSON 路径（以及 SMTP 授权码），勾选「自动拉起隧道」和「启用邮箱验证码门」，点保存——**全部即时生效**。

## 隐私与安全底线

- **绝不把 token、Cookie、邮箱授权码、隧道密钥写进源码或安装包**；运行期敏感值仅存于本机权限 `0600` 的配置文件（`~/.dsh/mobile-qr-gate.json`）和 `~/.cloudflared/` 凭证文件中。
- 邮件通知只发送**代理域名地址**，绝不发送登录 token 或 Cookie。
- 提醒：**DSH 的有效会话 Cookie 本身具备 owner 权限**（包括官方终端能力），请像保护 SSH 私钥一样保护你的登录 Cookie 和登录 token；开启邮箱验证码门正是为了在外部公网多加一道独立防线。

## License

MIT

## 0.4.11 验证规则调整：门禁票绑定单次 DSH 运行 + 启动自动发验证码邮件

- **每次 DSH 启动自动发一封验证邮件**：代理启动（或隧道域名就绪）后，自动向 `email` 机主邮箱发送一封启动验证邮件，内容包含当前网关访问地址和一枚本次启动的 6 位验证码（10 分钟有效、单次使用作废、错 5 次作废）。每次 DSH 运行最多只发一封成功邮件（隧道断线重连不会重复发），SMTP 发送失败自动间隔 30 秒重试最多 4 次。若机主超过 10 分钟才打开页面，页面「发送验证码到机主邮箱」按钮仍可正常获取新码。
- **DSH 关闭后旧网关验证立即作废**：默认 `sessionBoundToBoot: true`（绑定单次运行），插件在内存中生成仅存在于本次进程生命周期的随机 `bootId` 派生门禁 Cookie 签名密钥（Cookie 版本前缀 `v2`），**从不落盘**。无论 DSH 正常退出还是被强杀，重启后上一次签发的所有门禁 Cookie（包括 WebSocket 握手）在密码学上均失效，必须重新验证一次。
- 若外部运营者确实需要跨重启 30 天长效门禁 Cookie，可在本地私有配置 `~/.dsh/mobile-qr-gate.json` 中显式设置 `"sessionBoundToBoot": false` 并重启插件恢复旧模式。
