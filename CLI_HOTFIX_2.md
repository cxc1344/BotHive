# BotHive v0.9.2-hotfix.2 · CLI 桥与登录

版本码 94。作为 v0.9.2-hotfix.1 的更新安装；不用清空 Bix、Ubuntu 工作区、聊天或账号。独立预览包 app.opengrok.debug 不是正式版签名，不能覆盖或读取正式版。此次保留相同的双架构离线 Ubuntu、Node、基础包和许可证，三个 AI 工具仍用官方发布渠道单独联网安装。

- **本机桥能开，错的代理不能联网。** 之前的 Node 会在执行桥脚本前读取全局代理，带路径、查询或片段的地址会造成 UND_ERR_INVALID_ARG。现在代理设置在本机回环鉴权后同步；即使配置无效，仍可打开 CLI 舱修正，不会自动清空或直连。网络页的地址应是 http://127.0.0.1:7890 这样的代理端口，订阅链接要走导入入口。不更改系统 VPN、设置、账号或证书校验。
- **每次外部操作按配置走。** 支持 HTTP、HTTPS 和 SOCKS5 的正向代理；下载按对应引擎的代理，保留子 Bot、引擎、全局的覆盖顺序。代理失效不回落直连。已经开始的安装保留该次选择的路由；要改变它，请取消并重新开始。底层第三方程序仍须尊重它收到的代理环境；这不是设备级防火墙，也不部署反向代理。
- **Codex 优先从官方 npm 安装。** CLI 舱和 Bix 都先通过 registry.npmjs.org 安装 @openai/codex；失败才使用有 SHA-256 的官方 GitHub 发布包。不会切换代理或使用未知镜像。新版本先装到临时目录并运行版本检查，确认成功后原子替换入口。失败或取消保留原版和账号文件，正在运行的旧进程不受影响。
- **Codex 授权有明确的结束状态。** 检测授权失败、控制进程退出、切换代理及回调超时。离开再打开 CLI 舱可继续或取消仍在进行的授权。浏览器回调不通时可选官方 codex login --device-auth，设备码只在官方页面输入，不需要把代码发给 Bot；服务条款、账号权限与网络要求仍适用。换令牌失败与回调超时不是一回事，设备码也需要本机访问 OpenAI。
- **Claude / agy 仍使用官方本机程序。** 处理分段输出，将提示链接限制到官方登录地址；只有程序要求时才接受一次授权码。按 agy 官方退出状态验证，避免把本地化输出误判为未登录。

## 本地验收

参见 BIX_HOTFIX.md 中 SDK 和 Gradle 步骤。使用 APK 随包的 Node 24.24.0 运行 tools/codex_install_selfcheck.js 和 tools/cli_login_selfcheck.js，它还复现了旧报错。使用 Node + OpenSSL 运行 tools/cli_proxy_transport_selfcheck.js，再运行原有 tools/cli_bridge_selfcheck.js。这些检查使用临时资料、假 CLI 和本机服务，不接入真实账号。实际 OAuth、厂商 VPN 和 Android 真机 PRoot 仍需实测。

第三方来源及完整许可请见 THIRD_PARTY_NOTICES.md；Ubuntu、Node、CA、PRoot 二进制与 hotfix.1 相同，可提供已验证的同一对应源码补充包。
