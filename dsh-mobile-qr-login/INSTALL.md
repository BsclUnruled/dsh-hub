# 安装与配置指引（dsh-mobile-qr-login v0.4.10）

本文面向首次安装本插件的用户，按顺序操作即可完成：**安装插件 → 建固定域名隧道（推荐）→ 开启邮箱验证码门 → 手机 App 登录**。

## 0. 准备条件

- 已安装 DSH（DeepSeek Harness）桌面版或 Web 版。
- 如果要走 Cloudflare 隧道（推荐命名隧道固定域名）：需要一个可托管到 Cloudflare 的域名（自有域名、允许改 NS 的免费域名如 `.pp.ua` / DigitalPlat `dpdns.org`，或便宜域名均可）。**不准备域名**也可使用匿名临时隧道（随机 `trycloudflare.com` 域名，受 Cloudflare 匿名限流影响，可能偶发 429）。

---

## 1. 安装插件

### 方式 A：通过 Release 包安装（推荐）
1. 在 Release 页面下载 `dsh-mobile-qr-login-0.4.10.tgz`（或 `.zip` 解压源码目录）。
2. 用 DSH 自带 CLI 安装到对应 profile（桌面版通常是 `desktop`，Web 版是 `web`）：
   ```bash
   dsh plugin --profile desktop add /路径/dsh-mobile-qr-login-0.4.10.tgz
   ```
   （若提示桌面 profile 由 Electron 托管，可直接在 DSH「插件」管理页通过安装本地包入口安装，或在关闭 DSH 后按 pnpm 包依赖方式添加。）
3. 插件依赖 `nodemailer`（SMTP 发信）和 `rate-limiter-flexible`（防爆破限流）会随安装自动下载。若包管理器提示 `minimumReleaseAge` 供应链保护拦截新版本依赖，DSH CLI 会自动把对应版本加入 `minimumReleaseAgeExclude`。
4. 安装后重启一次 DSH 使插件加载。

### 方式 B：从源码目录打包安装
```bash
npm pack
dsh plugin --profile desktop add ./dsh-mobile-qr-login-0.4.10.tgz
```

> 安装默认状态：邮箱门**关闭**，自动隧道**关闭**，所有设置框为空——新用户不会被锁在门外。`cordis.patch.yml` 仅在你启用插件时联动官方网页选目录模式（`browse`），禁用/卸载插件时自动还原。

---

## 2. 安装并登录 cloudflared（用于 Cloudflare 隧道）

下载官方二进制放到 `~/.local/bin/cloudflared`（或任意你指定的固定路径）：

**Linux x86_64：**
```bash
mkdir -p ~/.local/bin
curl -fL -o ~/.local/bin/cloudflared https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64
chmod +x ~/.local/bin/cloudflared
```

**macOS：** `brew install cloudflared`（或下载官方二进制放入 PATH）。

如果你放在别的固定位置（例如 `/opt/tools/cloudflared`），后面在插件设置「高级设置 → cloudflared 可执行文件完整路径」里填入该绝对路径即可，插件优先使用你填写的路径。

---

## 3. 创建命名隧道并绑定固定子域名（强烈推荐：永久固定、不受匿名 429 限流）

### 3.1 把域名接入 Cloudflare（免费套餐）
1. 在 Cloudflare 控制台「添加域名」填入你的主域名（如 `example.com`），选 **Free** 套餐。
2. 在域名注册商/DNS 商处把名称服务器（NS）改成 Cloudflare 分配的两个地址。
3. 等 Cloudflare 检测为 **Active**（一般几分钟到十几分钟；新域名 Universal SSL 证书首次签发可能需等待 10～25 分钟才完成 HTTPS 握手，属于正常过程）。

### 3.2 授权并创建隧道（在本机终端执行）
```bash
# 1) 登录授权：终端会输出一个 dash.cloudflare.com 链接，浏览器打开选中你的域名点 Authorize
cloudflared tunnel login

# 2) 创建命名隧道（把 my-dsh 换成你喜欢的名字），记下输出的 UUID 和 credentials json 路径
cloudflared tunnel create my-dsh
# 输出示例：
#   Tunnel credentials written to /home/you/.cloudflared/<UUID>.json
#   Created tunnel my-dsh with id <UUID>
chmod 600 ~/.cloudflared/<UUID>.json

# 3) 绑定子域名 CNAME（自动在 Cloudflare DNS 创建记录并开启代理，无需手动建记录）
cloudflared tunnel route dns my-dsh dsh.example.com
```
（如果 `cloudflared` 不在 PATH，把上面的 `cloudflared` 换成你的完整路径。）

### 3.3 在插件设置页填写并启动
打开 **DSH → 插件 → dsh-mobile-qr-login** 详情页，找到「**邮箱安全门与访问域名**」卡片：

| 设置项 | 填什么 | 说明 |
|---|---|---|
| `email`（机主邮箱） | 例如 `you@qq.com` | 接收登录验证码和域名上线邮件 |
| `domain`（可选固定域名） | 例如 `dsh.example.com` | **填了就进入命名隧道模式**，永久固定；留空则使用匿名随机临时域名 |
| 高级设置 → `cloudflaredPath` | 例如 `/home/you/.local/bin/cloudflared` | 建议明确填绝对路径（留空会自动查找常见路径） |
| 高级设置 → `命名隧道 UUID` | 第 2 步输出的 `<UUID>` | 命名隧道模式必填 |
| 高级设置 → `凭证文件路径` | `/home/you/.cloudflared/<UUID>.json` | 与上面 UUID 对应的 JSON 凭证文件绝对路径 |
| 开关：`自动拉起 Cloudflare 隧道` | 勾选 | 保存后立即拉起并后台托管 |

点「**保存设置**」后：插件会在本地生成独立的 `~/.cloudflared/mobile-qr-named.yml`（ingress 指向 `http://127.0.0.1:<本机代理端口>`），拉起命名隧道；首次连上后会向 `email` 发一封「DSH 代理新域名已就绪」邮件（只含域名，不含 token/Cookie）。

---

## 4. 配置 SMTP 开启邮箱验证码门

邮箱门与隧道相互独立：可以先开隧道测通，再开邮箱门。

1. 在邮箱服务商后台获取 **SMTP 授权码 / 应用专用密码**（**不是邮箱登录密码**）：
   - **QQ 邮箱**：网页版「设置 → 账户 → POP3/IMAP/SMTP 服务」开启后短信验证获取 16 位授权码（发件 SMTP 自动匹配 `smtp.qq.com:465`）；
   - **163 / 126 邮箱**：设置中开启 SMTP 服务获取授权码；
   - **Gmail**：开启两步验证后生成应用专用密码；
   - ⚠️ **Outlook 个人邮箱注意**：微软已对个人 Outlook.com 邮箱禁用传统 SMTP 密码认证（会报 `SmtpClientAuthentication is disabled`）。建议使用 QQ/163 邮箱作为发件（`smtpPass` 填其授权码），验证码发往 Outlook 邮箱收。
2. 在插件设置页展开 **「高级设置」**：
   - `SMTP 发件邮箱`：填提供 SMTP 授权码的那个邮箱（若只填一个邮箱自发自收，可保持 `sender` 与 `email` 一致）；
   - `smtpPass`：粘贴 SMTP 授权码（保存后密码框自动清空，不会回显明文；下次修改时留空表示不修改）。
3. 勾选「**启用邮箱验证码门**」，点「**保存设置**」。**保存即热生效，不需要重启 DSH。**

开启后的效果：
- 外部通过代理端口（含公网隧道域名）访问时，先看到「进入前的安全验证」页面；输入验证码前 **所有 DSH 页面、RPC API、WebSocket 一律被网关拦截，不会转发给 DSH 本体**。
- 发件/收件关系：网页端只显示打码后的收件邮箱（如 `y***@qq.com`），访客只能点「发送验证码」和「输入验证码」，**不能填写任意收件邮箱**（防止被滥用成垃圾邮件转发器）。
- 防爆破/防刷：验证码 10 分钟过期、单次使用作废、连错 5 次作废；按 IP 与全局限流（发送：每 IP 3 次/分、全局 6 封/10 分；验证：每 IP 8 次/5 分，超限锁 15 分钟）。
- 网关 Cookie：`dsh-gw-auth`，HMAC-SHA256 签名、`HttpOnly`、`SameSite=Strict`（HTTPS 下带 `Secure`），默认与单次 DSH 运行绑定，DSH 关闭重启即失效（最长 24 小时浏览器保留期）。

---

## 5. 手机 DSH App（build-24 或更新版本）连接步骤

1. 电脑端保持命名隧道与插件运行（可用公网网络/手机 4G 直接访问 `https://dsh.example.com` 验证，应看到邮箱验证码页）。
2. 手机 App「手动填写代理域名」填入 `https://dsh.example.com`，点「保存并连接」（**只需填这一次，以后不变**）。
3. 在邮箱验证码页发送验证码 → 去邮箱拿 6 位数字 → 填入点「验证并进入」。
4. 回到 App 的扫码功能，扫电脑 DSH 插件详情页的登录二维码：App 只提取 `token`，使用当前代理域名登录 DSH（DSH 本体登录 Cookie 免重复扫码（外层邮箱门禁按每次 DSH 运行重新验证））。

---

## 6. 本地配置、隐私与应急恢复

- **本地私有文件（不进安装包、不上传 GitHub）**：
  - 网关与隧道配置：`~/.dsh/mobile-qr-gate.json`（权限 `0600`，保存邮箱、SMTP 授权码、隧道 UUID、凭证路径及本地生成的 `cookieSecret` 签名密钥）；
  - Cloudflare 凭证：`~/.cloudflared/cert.pem` 与 `~/.cloudflared/<UUID>.json`（权限 `0600`/`0400`，请保密，不要提交到任何仓库）。
- **一键吊销所有手机的门禁 Cookie**：在 `~/.dsh/mobile-qr-gate.json` 中修改 `cookieEpoch`（例如改成 `2`）并在插件设置页保存或重启插件。
- **如果 SMTP 配错导致邮箱门 503 把自己也拦住（设计为“失败关闭”，绝不误放外人也绝不放行）**：
  在电脑本机直接打开 `~/.dsh/mobile-qr-gate.json`，将 `"enabled"` 改为 `false`，保存后重启 DSH 即可关闭邮箱门；之后去插件设置页改好 SMTP 授权码再打开。
- **卸载零残留**：禁用或卸载插件时，`cordis.patch.yml` 的选目录联动自动还原，插件托管的 `cloudflared` 子进程与定时器全部终止清理，活跃 WebSocket 强制断开。

### 补充说明（v0.4.11 起）：门禁票随 DSH 重启过期
- 从 `0.4.11` 起，邮箱门默认采用“单次运行绑定”：每次 DSH 启动时插件会自动向你的 `email` 邮箱发送一封包含当前域名地址和 6 位启动验证码的邮件，同时上一次运行签发的所有门禁 Cookie 立即失效。
- 因此每次重启 DSH 后，手机端都需要重新验证一次邮箱码（可以直接用启动邮件里的验证码，若超过 10 分钟过期则在页面点「发送验证码」取新码）。网关验证通过后仍需 DSH 自身的登录 Cookie / 扫码 token 登录（DSH 登录 Cookie 不随网关规则失效，一般不需要重新扫码）。
