# BotHive 0.9.2-hotfix.1 · Bix

在原来的 0.9.2 上升级，版本码 93。保留正式包名 `app.opengrok`，不移动旧标签。调试预览包使用 `app.opengrok.debug`，可与正式包并存，不能读取或覆盖正式包的数据。

## 在哪里用

1. 打开「对话」。右上角的 Bot 菜单可以切换到本机 Agent。Agent 仍然需要设备模型和手机授权；切回 Bot 不会把设备权限交给 Bix。原有主智能体和配置不因升级被替换。
2. 在 Bot 页点「一键准备工作区」，先阅读并同意 CLI 舱说明。ARM64 和 x86_64 手机先在本机解包 Ubuntu 与 Node.js，建议预留 1 GB 可用空间。看到「本机工作区已就绪」后，再主动点「联网准备三个工具」，首次下载可能消耗数百 MB 以上流量，推荐 Wi-Fi。检查通过后选一个工具，再选登录方式。登录只在官方流程中进行；若官方页面要求回填授权码，请在专用输入框填写，不要发到聊天里。
3. 返回后会复查登录和工具状态。也可使用已经验证的账号。准备或登录失败可以重试、取消、改选工具或打开 CLI 舱。不会因为切回应用就假定已登录，也不会自动向模型发消息。
4. 点左上角菜单查看或新建子 Bot。创建者决定名字，头像从十二只不同造型的小 Bix 中随机分配，改名和重启不会重抽。已有自定义头像保留，原来恰好叫 Bix 的助手也不会被提升成主 Bot。
5. 点某位助手即可单聊；点聊天顶部形象看「处理中」和最近任务，再点任务看详情。主 Bix 汇总当前助手，子 Bot 只看自己的记录。活动页不会偷偷启动工具；如果桥未连接，会提示记录暂不可用。

## 释放与恢复

- 在侧栏点子 Bot 旁的释放按钮并确认。它会从活动列表移除，闲置的本地会话会停止。打开「已释放」可在 **释放后的 30 天内** 恢复原来的助手和聊天。恢复不自动重放或执行任务。新建和恢复有飞入反馈，手动释放有飞走反馈，关闭动效后使用文字提示。
- 「自动释放」默认关闭，可选连续闲置 7、14、30、60、90 天，从启用或修改设置之后计时。主 Bix 和设备 Agent 不适用。使用中、排队、待审批、登录中或有群聊、例行任务、工作流、未完工单等关联的助手会被保护。单纯的 CLI 进程闲置休眠不属于释放。
- 应用启动和进程存活时约每 15 分钟检查一次。过期后不再提供恢复；如果停机或清理遇到冲突，下次安全检查时再清理。清理仅针对该助手的私聊、独有本机文件和会话等，不删除其他助手、已共享的历史信息、公共 CLI 环境、云端机器或服务商账号。不要把它当作外部备份或云端数据擦除工具。

## 安装边界

- APK 实际包含两个完整 Ubuntu Base 24.04.3 rootfs（ARM64、x86_64）、两套 Node.js 24.24.0 与 npm、npx、Mozilla CA 证书、PRoot、CLI 桥和两个 MCP 脚本。首次在本机校验并解包，包含 bash、apt、dpkg、tar、gzip 等基础工具，不会在后台执行 apt update。Python、Git、curl、ffmpeg 等扩展工具不在基础镜像里。旧版 32 位 ARM 设备仍需联网下载系统，32 位 x86 不支持该系统。
- Codex、Claude Code、Antigravity CLI（`agy`）**另行联网安装**。安装、授权及模型调用不属于离线能力。第一步本机清单只检查文件，不启动任何账号工具。已有代理的保护规则仍生效，代理不可用时不回退直连。
- Ubuntu 使用固定 SHA-256；Bix 路径使用 Node 官方发布、OpenAI 官方发布或官方 npm、Anthropic 官方 SDK/CLI、Google 的 Antigravity CLI 清单。已经能运行的工具不会重装；安装后再次检查 Linux、Node 和三条版本命令。已有却无法运行的工具需要确认修复。账号、配额和服务费用由各家服务商决定。
- CLI 共用一个 PRoot Linux 用户空间，按工具使用不同 HOME，按助手分工作目录和会话。PRoot 不是独立内核、虚拟机或防恶意代码的强隔离。这里只包含官方 Claude Code 路径，**未捆绑或运行第三方 Claude Cage**，不更改账号风控或网页指纹，不包含任何登录凭据。
- 本机桥仅监听 127.0.0.1，使用随机令牌。仅数值回环 HTTP 连接直达并禁止重定向，不改变服务商或下载的网络设置。启动时核对就绪行、进程和监听端口；短暂连接失败在同一个端口重试，退出时及时失败，避免轮询引发连续换端口。不同厂商的 VPN 或安全策略仍需在真机上检查。

## 本地复测

使用 Android SDK 35、Gradle 8.9、JDK 17 或 21、Python 3.9+。预览构建不读取正式签名变量。

Gradle 在 preBuild 自动运行 tools/fetch_bix_runtime.py，从 tools/bix-runtime.lock.json 中的官方地址取得 5 个输入（约 169 MiB），逐项核对大小与 SHA-256。缓存默认在 Gradle 用户目录下 caches/bothive/runtime，可用 -PbixRuntimeCache=/path/to/cache 指向预存的原始文件。缓存有误会报错，不会悄悄换源；有本地依赖和 PRoot 后支持 --offline 构建。压缩包不提交到 Git。资产保留原始字节，详见 THIRD_PARTY_NOTICES.md 和 APK 内的包源索引。

```sh
bash tools/fetch_proot_android.sh
gradle -PbixPreview=true :app:testDebugUnitTest :app:assembleDebug
gradle -PbixPreview=true -PbixUiTests=true :app:testDebugUnitTest
node tools/cli_bridge_selfcheck.js
node tools/computer_mcp_selfcheck.js
node tools/hive_mcp_selfcheck.js
python3 tools/guard_selfcheck.py
python3 tools/tar_mirror_selfcheck.py
```

第二条 Gradle 测试命令额外启用 Robolectric Android 14 和原生 Compose 视图测试，视图输出在 `app/build/reports/bix/`。登录后端与 ACP 命令使用隔离夹具；另有真实本机 HTTP 监听测试。测试不使用真实账号，不包含 Android 手机上的 PRoot 冷安装、真实 OAuth、厂商 ROM、VPN 或正式签名覆盖安装验证。

在 x86_64 Linux 主机上可先设置 BIX_TEST_APK 为上面生成的 APK 绝对路径，再运行 gradle -PbixPreview=true -PbixUiTests=true :app:testDebugUnitTest --tests '*BixArchiveTest' --rerun-tasks，让生产解包器读取实际 APK。之后从项目根目录运行 python3 tools/bix_runtime_smoke.py "$BIX_TEST_APK"（安装 Linux PRoot、qemu-aarch64）。若环境禁止 ptrace，添加 --direct，直接由包内 glibc 和 QEMU 运行基础命令与桥。该模式不验证 Android 上的 PRoot 或任何账户。

真机验收建议：在独立调试版断网完成第一步，确认本机已就绪而三个模型工具仍待安装；再联网点按钮准备工具，再分别检查浏览器往返、取消重试、首次发消息、重启后保留会话。检查有无系统 VPN 时桥能否就绪；如仍失败，保留已脱敏的阶段与错误类型，不要公开登录链接、令牌或授权码。正式升级前自行备份重要对话。
