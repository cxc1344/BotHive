# BotHive 0.9.2-hotfix.13

基于 hotfix.12 的源码修订，versionCode 105。保留旧版启动兼容修复、动态 DNS、原有 Codex 浏览器、设备码和 API Key 登录。未修改正式签名配置。

## 手机端

在 Bix 或 CLI 舱的 Codex 页面选择 ChatGPT 直连或 Pi 登录。授权模块随 APK 安装，不需要额外安装 Pi。首次使用仍需已有可运行的 Codex 和能连接 OpenAI 的网络。

- 建议先试 ChatGPT 直连。BotHive 以自己的名称注册，使用随机本机回调端口。授权页需允许使用 ChatGPT 套餐。仅完成身份验证而没有模型调用权限时会明确提示。支持的模型受账号和套餐限制。
- Pi 登录使用 Pi AI 的 OpenAI Codex 浏览器授权模块，使用 localhost 的 1455 端口。它和旧浏览器登录会访问相同的令牌端点，切换入口无法解决该端点在整个网络不可达的问题。端口被占用时先结束其他登录或用直连。
- 两种新方式使用单独的本地授权记录。切换前先退出当前授权。已存在的原生 Codex 登录文件不会被新方式删除，退出新方式后原生账号可能重新出现。退出直连时会尝试远端撤销。撤销未确认时可到 ChatGPT 的连接设置检查。退出 Pi 清除本地授权。
- 若仍然卡顿，请检查 VPN 是否覆盖 BotHive、CLI 舱的代理地址、系统时间及默认浏览器。不要分享完整回调地址、设备码、授权文件或令牌。

## 实现与验证范围

直连使用 OAuth PKCE、state 和 nonce，校验签名、账号和套餐权限。按 OpenAI 的 [Codex app-server 文档](https://developers.openai.com/siwc/token-sharing-open-source) 配置 Responses 提供方。Pi 通过 app-server 的 chatgptAuthTokens 接口提供外部登录。登录过程在独立 Node 进程中运行，沿用 CLI 舱为 Codex 配置的代理。刷新令牌不会通过 Android 本地 HTTP 状态接口返回。凭据是应用私有 Linux 工作区内的权限 0600 文件，未加密。不要向不可信脚本或代理开放该工作区。

运行 node tools/cli_oauth_selfcheck.js 验证两种授权模块。测试使用本机回调、模拟签发服务和模拟 Codex，检查取消、错误 state、登录、刷新、权限、模型请求和退出。旧路径使用 node tools/cli_login_selfcheck.js。Android 构建与测试命令见 BIX_HOTFIX_12.md。未实测真实账号、运营商网络、VPN、HarmonyOS 设备或正式签名升级。

## 来源

- [DSH Go SIWC](https://github.com/ccch1mneyyy/dsh-Go/blob/main/app/assets/engine/auth/siwc/oauth.mjs) 的 MIT 标记模块，源文件 blob a09325503e924634171d81986a00247644063135。调整注册名，许可见 siwc-LICENSE.txt。
- [Pi AI](https://github.com/earendil-works/pi/tree/main/packages/ai/src/auth/oauth) 1.10.0 的 OpenAI Codex OAuth、回调、PKCE、设备码、环境及页面辅助模块，保留 MIT 许可 pi-LICENSE.txt。移除 TypeScript 类型并调整本地导入、回环绑定、端口冲突处理、令牌请求超时及解码。没有引入完整 Pi 运行时。
