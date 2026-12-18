# BotHive 0.9.2-hotfix.8 · Bix 代转测试

基于已交付的 v99 / 0.9.2-hotfix.7 完整源码，源 ZIP SHA-256：
`8084c03497caba4db6ef60fbfc805021e1d0fc56c7d42b8d986dba205eaeea3f`。

- 给主 Bix 发「告诉巡检蜂：你好」，核对准确收件人和原话后点 **确认转交**。只在该本地子 Bot 的独立对话里收到带「由 Bix 转交」来源的原文。可以从回执直接打开该对话。
- 「创建巡检蜂并对它说你好」先由 Bix 拟定资料并请你确认创建；创建落盘后，App 才单独显示代转确认。只确认创建、取消转交或者只说创建，都不会自动下发任务。
- 普通对话、被引用的示例、旧聊天、模型输出、子 Bot 的答复都不是代转授权。不猜没有唯一对应的 Bot，不转发附件、不读取其他聊天，也不替用户传凭据。
- CLI：App 校验主/子会话、桥接实例和子 Bot 的任务模型选项，确认后只接受真实、持久化的子会话回执。若原主 Bix 的 CLI 还没退出这轮，最多短暂等待空闲，不抢占，不为子 turn 同步等待结果。响应丢失只读回查，不自动重发。
- Key：只有已配置的子 Bot 能运行，使用它原来的任务模型、隔离工作区与确认规则。先保存对话原文，排队时锁定该连接，不因等待而切到新配置。子 Bot 不获得任何代转工具或自动再派发能力。
- 正式 applicationId 与原 preview 构建行为不变。只有显式指定 `-PbixRelaySandboxPreview=true` 的 debug 会使用独立 `app.opengrok.relaysandbox` 打包。它不会覆盖 `app.opengrok.debug`，也不会继承已登录账号。请勿卸载旧包来安装此测试包。

## 可复核测试

- `BixRelayIntentTest`：字面发送、否定/引用/普通工作隔离、组合指令、凭据、可信消息来源和重放。
- `BixDelegationPanelAndroidTest`、`BixRelayUiAndroidTest`、`CliChatNavigationTest`：使用 Android 真实 Compose 入口、隔离 Store 和本机 HTTP fixture。无真实账号。
- `node tools/cli_relay_selfcheck.js`、`node tools/cli_profile_create_selfcheck.js`：运行实际桥接代码与伪造的本地 CLI 协议，不登录真实服务。其他兼容性脚本详见此前版本说明。
