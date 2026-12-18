# BotHive 0.9.2-hotfix.12 · Codex 登录

基于 hotfix.11 兼容性修订版，versionCode 104。保留原签名配置。仅使用 Debug 构建验证。

## 变化

- 对照 [DSH Go 的 CLI 登录实现](https://github.com/ccch1mneyyy/dsh-Go/blob/main/runtime/agent-host/lib/agents/login.js) 独立实现。Bix 和 CLI 舱首选 Codex 官方设备码流程。已有账号先检查本地状态，切换账号先退出。保留浏览器回调和 API Key 入口。
- 只有收到官方验证页和一次性代码后才展示挑战。长按选择设备码，打开官方页面完成授权。只输入自己刚刚发起的代码。若账号未开启设备码登录，请检查 ChatGPT 安全设置或使用浏览器登录。
- 设备码子进程启动后最多等 20 秒获取挑战，整个流程最多 15 分钟。保留原有代理限制。工作区启动及登录前同步当前网络提供的可用 DNS，没有可用地址时保留原配置。
- 浏览器回调页面出现 token_exchange_failed 表示令牌请求失败。设备码可跳过回调，但也需要 BotHive 能连接 OpenAI。手机上 ChatGPT 能使用不能证明 VPN 覆盖 BotHive。请检查应用分流、CLI 舱代理及系统时间。不要分享回调网址、设备码或账号文件。

## 验证

运行 node tools/cli_login_selfcheck.js 和其余 tools 下的 selfcheck 脚本。Android 测试命令为
```sh
gradle -PbixPreview=true -PbixUiTests=true :app:assembleDebug :app:testDebugUnitTest --tests '*LegacyLaunchTest' --tests '*CliDnsTest'
```
本地模拟测试不涉及真实账号、实际 VPN、HarmonyOS 真机或正式签名覆盖安装。
