# DSH Hub

DSH Hub 是一个社区维护的非官方 Android 客户端与配套插件仓库，包含：
- **DSH Hub Android App**（本仓库根目录与 `android/`）：基于 Tailscale Android 客户端源码（`tailscale-android`）修改而来，内置 libtailscale VPN、DSH 全屏 WebView、扫码 token 登录、分阶段连接探测与登录到期本地提醒。Release 标签形如 `build-<run_number>`。
- **dsh-mobile-qr-login 插件**（[`dsh-mobile-qr-login/`](./dsh-mobile-qr-login/)）：独立的 DSH 插件，提供登录二维码卡片与内置 Tailscale 反向代理，单独以标签 `plugin-*` 发布。

> **非官方声明 / Non-affiliation**
> 本项目是独立的社区修改版，**与 Tailscale Inc. 无隶属、赞助、背书或官方支持关系**。Tailscale 是 Tailscale Inc. 的注册商标（用于描述网络兼容性与上游组件归属）；WireGuard 是 Jason A. Donenfeld 的注册商标。Tailscale 官方客户端请从 [Tailscale 官网](https://tailscale.com) 获取。
> 本项目的 Bug 与问题请提交到本仓库的 [Issues](https://github.com/BsclUnruled/dsh-hub/issues)，请勿向 Tailscale 官方 issue 追踪器提交与本改版相关的问题。

## 下载与构建

### Android APK
- 从本仓库 [Releases](https://github.com/BsclUnruled/dsh-hub/releases)（`build-*`）下载 `DSH-hub.apk` 及 `.sha256` 校验文件。
- GitHub Actions 工作流 `.github/workflows/build-dsh-app.yml` 会在 `main` 有安卓相关变更时自动构建并用固定签名证书签名（`dsh-mobile-qr-login/**` 子目录的改动已通过 `paths-ignore` 排除，不会触发 APK 构建；也可在 Actions 页面手动 `Run workflow`）。
- 应用包名为 `com.dshhub.app`（与官方 `com.tailscale.ipn` 不同），界面内产品标签为 `DSH` / `DSH Hub`。

### 本地构建
需要 Go、Android SDK / NDK（与 CI 对齐的版本见 workflow 文件）和 JDK 21：
```sh
make version libtailscale GOMOBILE_TARGET=android/arm64 NDK_ROOT="$ANDROID_HOME/ndk/23.1.7779620"
cd android && ./gradlew assembleDebug --no-daemon
```
原版上游构建说明可参考上游仓库：[tailscale/tailscale-android](https://github.com/tailscale/tailscale-android)。

## dsh-mobile-qr-login 插件

- 说明与安装：[dsh-mobile-qr-login/README.md](./dsh-mobile-qr-login/README.md)
- 交给其他电脑 Agent 的自动配置文档：[AGENT-TAILSCALE-SETUP.md](./dsh-mobile-qr-login/AGENT-TAILSCALE-SETUP.md)
- 最新插件 Release：[`plugin-v0.3.0`](https://github.com/BsclUnruled/dsh-hub/releases/tag/plugin-v0.3.0)

## 开源许可证与第三方归属

本项目尊重并保留所有上游版权与许可证声明：

1. **Android / Go 代码（基于上游 Tailscale Android 修改的部分）**：
   适用根目录 [`LICENSE`](./LICENSE) 中的 **BSD 3-Clause License**（原文 `Copyright (c) 2020 Tailscale & AUTHORS. All rights reserved.` 完整保留，不修改、不删除），上游 [`PATENTS`](./PATENTS) 专利声明一并保留。BSD 第 3 条规定，未经 Tailscale Inc. 事先书面许可，不得使用 Tailscale Inc. 或其贡献者名称对本衍生产品进行背书或推广——本项目已通过界面标签、README 与 About 页明确标注为独立非官方版本。
2. **`dsh-mobile-qr-login/` 子目录插件**：
   为独立编写的代码（不复制 Tailscale 源码，仅通过调用公开 CLI `tailscale ip -4` 与标准 HTTP/TCP 代理协议工作），以 **MIT License** 发布，见 [`dsh-mobile-qr-login/LICENSE`](./dsh-mobile-qr-login/LICENSE)。其中浏览器端二维码生成算法改编自 MIT 许可的 Nayuki QR Code generator，相关版权声明已收录于该子目录的 `LICENSE` 文件中。
