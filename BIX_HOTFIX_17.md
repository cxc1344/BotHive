# BotHive 0.9.2-hotfix.17

从 hotfix.16（`7fa8ce93`）升级，versionCode 109。`/v1/health` 的桥版本是 `0.9.2-hotfix.17-direct`，用来和另一条已占用 `0.9.2-hotfix.17` 的桥区分。正式签名配置不变。

Android 不允许 `versionCode 109 → 108` 降级覆盖安装。真机回滚至 `7fa8ce93` 需卸载重装（会丢本地数据），或基于 `7fa8ce93` 发 `versionCode = 110` 的回滚包。

## 在手机上恢复

ChatGPT 直连登录后，发送消息不再启动 Codex `app-server`，也不再走 ChatGPT 工作区发现。若仍失败，打开 CLI 舱查看网络，或请求本机桥的诊断（不含令牌）。Pi 登录仍走 Codex；工作区失败时错误里会带 `method`、DNS 分族结果、TLS 状态和 guest 内 `codex` 二进制类型。请勿分享令牌或回调地址。

## 诊断与改动

hotfix.16 的 GPT 直连虽然换成了套餐令牌，会话仍交给 Codex。Codex 在 `account/read` 和工作区发现失败时会报 `workspace routing discovery failed`，流连接失败时会一直 `Reconnecting... waiting for network`。

本次把 `siwc` 从 Codex 拆出：Node 直接请求 `GET /v1/models` 和 `POST /v1/responses`。POST 不自动重放一轮；只有流尚未开始且明确是令牌失效时，才刷新并重发一次。模型列表最多再试一次。访问令牌只放在请求头，不进 shell 环境，也不进日志。诊断只报告 `chatgpt-private.json` 的 `method`。

Node 直连使用分族 c-ares 解析：IPv4 与 IPv6 各用独立 channel，`timeout: 2000`、`tries: 2`，遇到 `EREFUSED` 再按 resolv.conf 里的服务器逐个回落。guest 的 Codex 是 `*-unknown-linux-musl`，musl 不识别 glibc 的 `options no-aaaa`，因此 `resolv.conf` 不写这个选项。Android 在默认网络变化时更新 guest DNS，并允许 VPN 下发的本机 DNS。已安装的 CA 包会补上 `/etc/ssl/cert.pem`。

Pi 仍使用 Codex。本修订不引入未完成的 `pi-acp`。子 Bot 创建仍走原来的草稿确认；桥重启不会重放未完成的一轮。

## 验证

- Node 24 运行 `tools/cli_*selfcheck.js`，以及新增的直连与分族 DNS 自检。
- 自检使用模拟授权服务和本机模型/Responses 服务，不使用真实账号。
- 未在手机 5G + VPN 上实测。
