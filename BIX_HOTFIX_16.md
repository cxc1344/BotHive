# BotHive 0.9.2-hotfix.16

从 hotfix.15 升级，versionCode 108，正式签名配置不变。

## 在手机上恢复

在最后一条错误下点击「检查 Codex 工作区」，或打开 CLI 舱中的 Codex。点击「重新检查工作区」。检查成功再发送一条消息，不会自动重放历史任务。

若 Pi 已授权但工作区仍未连接，可直接选择「ChatGPT 直连」并在官方页面确认使用套餐。只有新授权成功才会替换 Pi 登录。直连也需要网络和账号许可。若仍失败，请检查 BotHive 的 VPN 分流和 CLI 舱中的应用代理或单个 Bot 的代理。请勿分享令牌或回调地址。

## 诊断与改动

本次截图的 workspace routing discovery failed 来自 Codex 对 ChatGPT 账号工作区的远端发现。这个错误本身无法区分网络、服务端状态或响应解析失败。它不能直接说明本地文件夹或指定模型有问题。

Pi 使用外部凭据。以前仅检查本地凭据就显示登录成功。现在检查和启动会话都通过官方 app-server 的 account/read 验证工作区。只有发现失败或超时时才额外重试一次只读检查，不重复发送消息。保留工作区限制和 TLS 校验。将外部登录与原生凭据隔离，显式指定已安装的 CA 包，发送和手动检查前重新读取 Android 网络 DNS。

## 验证

- node tools/cli_oauth_selfcheck.js 检查持续失败、恢复、单次发送、取消与切换直连。使用模拟 Codex 和授权服务。
- python3 tools/codex_workspace_fixture.py 使用本机真实 Codex 进程和临时目录，模拟工作区服务先返回 503 再恢复。开发环境为 Linux x86_64，Codex 0.172.0-alpha.2。
- 对照 [Codex 0.178.0 工作区发现逻辑](https://github.com/openai/codex/blob/rust-v0.178.0/codex-rs/app-server/src/request_processors/account_processor/workspace_routing.rs) 检查错误来源。
- 未用真实账号、手机 VPN 或正式签名实测。服务持续不可达时本修订无法保证 Pi 登录能够调用模型。
