# 给 AI Agent 的自动配置说明（Tailscale + dsh-mobile-qr-login 内置反代）

> 你是一名运行在某台电脑上的 AI Agent。请按本文为用户配置手机远程登录该电脑的 DSH。
> **先读完再动手**：需要管理员权限（`sudo` / 管理员 PowerShell）或让用户打开浏览器登录 Tailscale 的步骤，必须先说明原因并取得用户配合，不要盲目重试或无限等待。

## 0. 工作原理（为什么不用改 DSH 的监听地址）

```
手机（DSH-hub App / 手机浏览器，开 Tailscale）
   │  http://<电脑Tailscale-IP>:3081/?token=...
   ▼
电脑 Tailscale 网卡 100.x.x.x:3081  ← 插件内置反代（只监听这个 IP）
   │  自动改写 Host → 127.0.0.1:<DSH端口>、Origin → http://127.0.0.1:<DSH端口>
   ▼
DSH 自身监听器 127.0.0.1:<DSH端口>（支持随机端口、支持 WebSocket，DSH 保持默认纯回环）
```

要点：
- DSH 后端保持默认的 `127.0.0.1` 回环监听即可，**不需要**给 DSH 加 `--host 0.0.0.0` 或 `--host <Tailscale-IP>`（桌面版随机端口也天然支持，反代每次请求实时读取 `ctx.webServer.getOrigin()`）。
- 插件反代默认只绑定 `tailscale ip -4` 得到的 `100.x` 地址，同一 Wi-Fi / 局域网上的陌生设备无法直接连这个端口。

## 1. 前置确认（先问或检查用户）

1. 手机必须安装并开启 Tailscale，且与电脑加入**同一个 tailnet**（或在 Tailscale 后台对电脑节点做了节点分享且手机已接受）。可用 `tailscale status` 查看对端手机是否在线。
2. 确认 DSH 运行方式与 profile：
   - 命令行 `dsh web` / `npx @deepseek-ai/dsh web` → profile 为 `web`。
   - 官方桌面 App / Linux AppImage → profile 为 `desktop`。

## 2. 安装并登录 Tailscale（按操作系统执行）

先检查是否已安装并拿到 IP：`tailscale ip -4`（能输出 `100.` 开头地址则跳到第 3 步）。

### Linux
- 安装：
  - Debian / Ubuntu / Fedora 等：优先执行 `curl -fsSL https://tailscale.com/install.sh | sh`（或先告知用户再执行对应发行版的官方包管理器安装，如 Fedora `sudo dnf install -y tailscale`）。
- 启动守护进程并登录：
  ```sh
  sudo systemctl enable --now tailscaled
  sudo tailscale up --accept-dns=false
  ```
  `tailscale up` 会打印一个 `https://login.tailscale.com/a/...` 链接（命令可能阻塞等待授权）。**后台运行它并把链接交给用户**，请用户在浏览器登录授权后，循环检测直到 `tailscale ip -4` 成功输出 `100.x.x.x`（总超时建议 3 分钟，超时则告知用户手动处理，不要杀进程重开导致链接失效）。
- 防火墙（仅当 firewalld 正在运行时检查）：
  ```sh
  sudo firewall-cmd --permanent --zone=trusted --add-interface=tailscale0 && sudo firewall-cmd --reload
  ```
  不要为插件端口单独对 `public` / Wi-Fi 区域放行端口。

### macOS
- 安装：`brew install tailscale`（或官方 App）。若用 App，CLI 路径为 `/Applications/Tailscale.app/Contents/MacOS/Tailscale`。
- 启动并登录：`sudo tailscaled`（需后台守护方式，若装的是 GUI App 则用 `open -a Tailscale` 启动后执行 `tailscale up`），把输出的登录链接交给用户。

### Windows（PowerShell）
- 安装：`winget install --id Tailscale.Tailscale -e --source winget`（安装后用新开的 PowerShell 或完整路径 `& "C:\Program Files\Tailscale\tailscale.exe"` 执行）。
- 登录：`tailscale up`，把登录链接交给用户完成授权。

## 3. 安装插件并（可选）配置端口

在电脑上执行（`<PROFILE>` 填 `web` 或 `desktop`）：

```sh
# 全局装有 dsh：
dsh plugin --profile <PROFILE> add dsh-mobile-qr-login
# 若没有全局 dsh（用 npx 跑 DSH 时）：
npx -y @deepseek-ai/dsh plugin --profile <PROFILE> add dsh-mobile-qr-login
```

如需本地包文件（`.tgz`）安装，把最后一项换成 `.tgz` 文件的绝对路径（本插件建议用官方 `dsh plugin` 命令安装，它会自动把包加进依赖与 `bundles`，不要手动软链接）。

**桌面版（`--profile desktop`）特别注意**：普通终端直接运行 `dsh plugin --profile desktop ...` 会被官方 CLI 拒绝（报 `profile "desktop" is managed exclusively by the Electron application`）。桌面版有两条官方路径：
1. 若插件已发布到 npm：优先让用户在桌面版 **插件市场（Plugins）** 里搜索 `dsh-mobile-qr-login` 点击安装（由桌面载体自己加进 `bundles`）。
2. 或在插件已解压目录（含 `package.json` 与 `node_modules` 依赖可解析处，能找到 `@deepseek-ai/dsh/lib/bin.js` 时）调用桌面载体自己的入口安装（含 `bundles` 同步，自动处理锁文件）：
   ```sh
   node -e "import('/path/to/@deepseek-ai/dsh/lib/bin.js').then(({runCli})=>{process.argv=['node','dsh','plugin','--profile','desktop','add','<包名或tgz绝对路径>'];return runCli({manageDesktopProfile:true})})"
   ```

**默认配置已开箱即用**：反代端口默认 `3081`，监听地址默认自动取 `tailscale ip -4`。若 `3081` 被占用（例如该电脑同时跑了别的 `dsh web` 在 `3081`），在对应 profile 的 `cordis.patch.yml` 末尾追加配置覆盖：

```yaml
- id: mobile-qr-login
  config:
    listenPort: 3088
    # listenHost: 100.x.x.x    # 一般不需要，默认自动探测；不要写 0.0.0.0（除非用户明确要求开放给整个局域网）
    # baseUrl: http://...      # 一般不需要，仅在外层另套了域名/HTTPS反代时填手机实际访问的前缀
```

改完端口后，插件页面与手机 App 都要用新端口（`http://100.x.x.x:3088`）。

## 4. 重启 DSH 使其加载插件（注意别把自己杀掉！）

**警告（针对 Agent 自身）**：如果你这个 Agent 本身就运行在被配置的 DSH 进程里，直接 `kill` DSH 或关闭其终端会中断你自己的会话并可能给用户留下未完成的操作。做法：
- 优先告知用户：“请完全退出并重新打开 DSH（桌面版直接关窗退出重开；`dsh web` 请按 Ctrl+C 后重新运行原启动命令）”，然后等待重启完成再验证。
- 若用户明确授权你代为重启，使用脱离当前进程组的延时脚本，例如 Linux：`nohup sh -c 'sleep 3; pkill -f "dsh web"; sleep 2; cd <工作目录> && nohup dsh web >/tmp/dsh-web.log 2>&1 &' >/dev/null 2>&1 &`（执行前先向用户确认原启动命令与端口参数，桌面版不要强杀用户未保存会话）。

## 5. 验收检查（重启后在电脑上执行）

1. `tailscale ip -4` 能输出 `100.x.x.x`。
2. 端口只监听在 Tailscale IP 上，而不是 `0.0.0.0`：
   - Linux/macOS：`ss -ltn | grep ':<端口>'`（macOS 用 `lsof -nP -iTCP:<端口> -sTCP:LISTEN`）
   - Windows：`netstat -ano | findstr :<端口>`
3. 反代链路 + 鉴权检查（未登录请求预期返回 `401`，证明请求已成功穿过反代到达 DSH 鉴权层，且 token 不会泄露）：
   ```sh
   curl -s -o /dev/null -w '%{http_code}\n' http://<Tailscale-IP>:<端口>/api/mobile-qr/token
   # 期望输出：401
   ```
4. 让用户在电脑浏览器打开 **插件（Plugins）→ `dsh-mobile-qr-login`** 配置页：
   - 页面应显示二维码、链接 `http://<Tailscale-IP>:<端口>/?token=...`，以及绿色的「内置反代运行中」提示。
   - 手机 App 里「服务器地址」填 `http://<Tailscale-IP>:<端口>`，然后扫码登录即可（扫码链接和 App 服务器地址会自动对应）。
5. 若手机仍连不上：检查手机 Tailscale 开关是否开启、两端是否在同一 tailnet、以及电脑 `tailscale ping <手机tailscale-ip>` 是否通。

## 6. 安全红线（Agent 必须遵守）

- 登录链接里带 `?token=...`，等同于登录凭证：**不要打印到公开 issue/日志平台、不要发给第三方、不要写进公开 README 或提交进 git**。向用户展示时只在本地对话或屏幕上显示。
- 不要把 `listenHost` 设为 `0.0.0.0` 或公网 IP，除非用户明确要求并知晓风险。
- 不要把 DSH 自身的 `--host` 改成 `0.0.0.0`；反代的存在意义就是让 DSH 保持回环安全。
