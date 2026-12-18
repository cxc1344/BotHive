# BotHive 内置 Taste Engine

- [官方 Taste Engine v5.5.0](https://github.com/cxc1344/taste-engine/releases/tag/v5.5.0) 对应 325f84e07a248b557e47c46db2dfaf101ee8674e。APK 资源使用官方通用 ZIP 的 135 个文件，另随附 MIT 授权和逐文件哈希来源清单；字体原 OFL 声明一起保留。
- 新装直接从 APK 注册 v5.5.0。已安装的 v5.1 只有名称、描述和内容同时匹配原厂指纹才会就地升级，沿用原技能 ID；自定义、无法识别和手动删除的记录保持原状。
- Key 模式在 `use_skill` 中可直接读取离线说明、29 世界目录、完整世界规范和参考样板。不访问用户文件，不执行上游 hooks，也不会自动安装到 Codex、Claude 或其他账号。
- 剩余 AI runtime 是否可运行设计验证、浏览器或 shell，仍取决于其实际工具和批准状态。打包验证：`python3 tools/taste_engine_bundle_selfcheck.py --apk path/to/app-debug.apk`。
