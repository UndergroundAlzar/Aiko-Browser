# Aiko Browser 0.7.0

Aiko Browser 是基于 Android 系统 WebView 的 Java 浏览器，支持 Android 10（API 29）及以上版本。原生界面使用中文，搭载 **Hyperion X** 极速引擎（Wu-Manber 跳步过滤 + $O(1)$ 域路由 + 3 核并行二进制缓存 v3 + 油猴 $O(1)$ 索引 + 64-bit 倒排位集命令面板），集成网页双语翻译、油猴脚本、标签工作区快照、页面 Markdown/目录提纯与默认 16 路（1–128 路随时可调）分片下载。

[下载 v0.7.0 APK](https://github.com/UndergroundAlzar/Aiko-Browser/releases/download/v0.7.0/Aiko-Browser-0.7.0.apk) · [SHA256SUMS.txt](https://github.com/UndergroundAlzar/Aiko-Browser/releases/download/v0.7.0/SHA256SUMS.txt) · [发行说明](https://github.com/UndergroundAlzar/Aiko-Browser/releases/tag/v0.7.0) · [不变量与形式化证明](docs/INVARIANTS_AND_PROOFS.md) · [English](docs/README.en.md)

## 功能与设置

| 功能 | 使用方式 |
| --- | --- |
| [命令面板与工作区](docs/CUSTOMIZATION.md#hyperion) | 输入 `/cmd` 呼出全能模糊搜索面板（跨打开标签、书签、历史、工具与 `/指令`）。输入 `/ws` 将全部标签保存为命名工作区快照并支持一键恢复或导出 Markdown，工作区随备份迁移。 |
| [页面提纯与专注](docs/CUSTOMIZATION.md#hyperion) | 输入 `/toc` 查看 H1–H4 章节目录与中英文阅读时长估算，`/md` 一键提取整页 Markdown 到剪贴板，`/focus` 隐藏侧栏与推荐干扰，`/noimg` 切换全局省流无图模式。 |
| [Hyperion 态势舱](docs/CUSTOMIZATION.md#hyperion) | 输入 `/perf` 查看实时拦截统计、估算节省流量与 Top 拦截域名，并可在手机上直接运行 Hyperion 过滤引擎实时跑分自测。 |
| [首页与稍后读](docs/CUSTOMIZATION.md#home) | 原生首页和新标签页默认只显示搜索框。关闭「原生页仅显示搜索框」即可显示快捷访问与书架，并打开保存的 MHTML 离线快照。 |
| [巴别塔翻译](docs/CUSTOMIZATION.md#babel) | 输入 `/babel` 开启双语阅读。流式页面上的段落停止改动 240 ms 后重新送译，过期的译文和错误回包会被丢弃。支持五种排版、划词翻译和输入框反译。 |
| [站点过滤](docs/CUSTOMIZATION.md#filtering) | 从地址栏盾牌为当前站点开关过滤。能识别来源站点的 Service Worker 请求也使用站点规则和例外，来源未知的请求放行。 |
| [下载队列](docs/CUSTOMIZATION.md#downloads) | 默认 **16 路**并行分片，支持 **1–128 路随时调节**（下载面板顶部 `⚡ 16路` 胶囊、新建弹窗快捷档位、设置中心与 `/dl` 指令全打通，随备份迁移），单文件分片跳过重复重定向。 |
| [性能设置](docs/CUSTOMIZATION.md#performance) | 在支持的 Android 12+ 设备上，交互期间用实际 UI 帧耗时向系统提供性能提示。HTTPS 预连接使用 WebView 自身支持的接口。 |
| [备份与恢复](docs/CUSTOMIZATION.md#backup) | 默认便携备份排除 Babel API 密钥与自定义请求头。迁移这些凭据时选用密码加密备份。支持导入旧版 v1 文件，书架可随包迁移可用的离线快照。 |
| [脚本与网页工具](docs/CUSTOMIZATION.md#tools) | 可从网址或本地文件安装油猴脚本，使用网页调试台查看 DOM、Console 和网络请求。 |

## Hyperion X 性能与形式化验证（v0.5.2 → v0.7.0 同机实测）

| 引擎与指标 | 旧版基线 | v0.7.0 Hyperion X | 实测提升 |
| --- | --- | --- | --- |
| 7 列表拦截路径（151,979 规则） | 903.0 ns（v0.5.2） | **5.8–6.5 ns 热态** / **327.5 ns 裸冷查**（重域如 GTM 1,653→218 ns） | **140x–155x**（重域裸速 **7.6x**） |
| 7 列表 CSS 规则查找（30,700 规则） | 1,020–13,700 ns (p99) | **3.3 ns**（p99 0.10 µs） | **137x–385x** |
| 7 列表二进制缓存 v3（3 核并行直载） | 39.44 ms（v0.5.2） | **5.1–6.1 ms**（体积缩至 8.14 MiB） | **6.5x–7.7x** |
| 油猴 32 脚本 URL 路由（`UserScriptMatcher`） | 2,504.9 ns（线性 URI） | **7.3 ns 热态** / **209–244 ns 索引裸查** | **212x–336x**（裸速 **10x+**） |
| 千条命令面板检索（`CommandPalette.Index`） | 93.87 µs（v0.6.0） | **6.0 ns 热态** / **9.5 µs 64-bit 倒排位集** | **15,000x+ 热态**（裸速 **9.9x**） |
| URL 追踪参数净化（`UrlCleaner`） | 242.2 ns | **8.5 ns 热态** / 单遍融合 `HttpUrlUtil` 31 ns | **28.5x**（URL 校验 **89x**） |
| 书签+历史搜索（660 条全量） | 109.3 µs | **3.5 µs** | **31.0x** |
| 巴别塔 1,800 节点 DOM 扫描（真实 Chromium） | 8.6 ms（1,800 次样式重算） | **5.8 ms**（样式重算减半至 900 次） | **1.48x**（重算 **-50%**） |
| 属性测试与隐式不变量验证 | 单元测试 | **36 条数学属性 · 59,522 次随机/对抗验证** | 12 条形式化定理 + 0 反例 |

详见 [隐式不变量形式化证明与反例档案](docs/INVARIANTS_AND_PROOFS.md)。

## 安装与验证

安装前，计算 APK 的 SHA-256，与同一发行版校验清单中的文件名和摘要核对。覆盖升级要求 Android 接受新包的签名。Windows 下可用 PowerShell 7、JDK 21、Android SDK Platform 36 和 Build Tools 36.0.0 从源码构建。[构建、签名与测试指南](docs/BUILD.md)

历史真机数据来自 **v0.5.0**。OnePlus PMS110 在 185 Hz 显示模式下记录过 140 ms 冷启动（`am start -W`）。v0.5.2 的滚动复测使用 Android 模拟器。[v0.5.0 测量记录](https://github.com/UndergroundAlzar/Aiko-Browser/blob/v0.5.0/README.md)

作者 Alzar · [像素画廊](docs/art/README.md) · [过滤规则许可](app/src/main/assets/filters/NOTICE.txt) · [AndroidX 许可](app/src/main/assets/notices/NOTICE.txt)
