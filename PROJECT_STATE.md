# 项目状态

## 当前版本

- 源码版本：`v0.13.63`
- `versionCode`：`101`
- 最新调试包：`app/build/outputs/apk/debug/YinYue-v0.13.63.apk`

## 洛雪端到端状态

- 运行环境语义：`env=mobile`
- 默认推荐源：`1010-mobile.js`（1010音源·手机版）
- 桌面版 `1010.js` 保留为备用对照源
- `core-script` 真源 E2E：1010 手机版/桌面版均成功返回酷我直链；旧 pdone 四源仍为外因失效
- 模拟器实测（梁静茹《勇气》）：
  - `YY-SPEED 竞速解析 115ms → kw`
  - `YY-SPEED 起播 958ms（脚本 kw@128k）`
  - `AudioPlaybackConfiguration ... state:started`
  - 无 B 站兜底、无全部候选失败

## 本轮修复

1. 洛雪脚本运行环境默认值统一为 `mobile`，避免桌面/安卓语义分裂。
2. 推荐活跃源默认导入从桌面版改为安卓手机版。
3. 真源端到端测试补充 1010 手机版与桌面版，并断言 `lx.env=mobile`。
4. 版本号更新为 `0.13.33 / 71`。
5. 新增 `SourceBatchProber`：从 5 个候选仓库抓取脚本，最多 300 个候选、并发 4、真实搜索元数据、独立洛雪引擎解析、直链 Range 探测，只导入健康源。
6. 健康源按支持平台数与响应时间排序，导入上限 30，`ScriptManager` 上限扩展到 50，并按健康度写入优先级。
7. 音源管理页新增“批量探测”入口与实时进度；全失败时显示失败摘要，明细写入 `logcat: SourceBatch`。
8. 修正播放兜底门禁：已尝试音源且失败时允许进入 B 站兜底，不再因为预算不足或候选已被尝试而直接跳下一首。
9. 修复 UTF-8 注释与 `versionCode` 同行导致 APK 缺失 `versionCode` 的打包问题。
10. 修复批量探测把 GitHub tree 相对路径直接拼成 raw URL 的根因，补齐仓库与分支。
11. 修复健康脚本导入时传空文本的问题；探测定时器超时、引擎初始化超时、脚本异常都会写入失败摘要。
12. 音源管理页直接显示批量失败明细，日志锚点覆盖探测开始、平台元数据、脚本加载、引擎初始化和失败原因。
13. 版本号更新为 `0.13.40 / 78`。
14. 修复无脚本源时兜底门禁误判：无音源脚本不再因 `attemptedAny=0` 被跳切保护拦截。
15. 修复 B 站音轨兜底 CDN 请求头：Bilibili/upos/Akamaized 请求补充 `Referer` 与桌面 UA。
16. B 站音轨兜底不再套用 MV 时长裁剪器，避免音频流因时长/分片异常卡在 buffering。
17. B 站兜底各阶段增加 `YY-SPEED` 日志锚点，便于区分 MV 搜索、直链解析与起播失败。
18. 版本号更新为 `0.13.41 / 79`。
19. 新增已导入音源健康检测模块 `ScriptHealthChecker`：完整加载启用脚本并等待 `inited`，并发 3。
20. 音源管理页新增“检测全部”入口，实时显示检测进度、正常数与失败数，结果写回 `lastTestOk`。
21. 应用启动完成脚本预热后自动执行一次已导入源健康检测，及时暴露失效源。
22. 版本号更新为 `0.13.42 / 80`。
23. **原唱/翻唱识别收口（2026-11-02）**：实体基准歌手改为"组内跨平台投票主流"，不再用搜索第一条；单平台/票数不足时保持 PENDING 绝不写 SUSPECT_COVER；`enforceLinkCapsForEntity` 只在主流=实体歌手时裁剪；PENDING 时与实体歌手一致的链接从历史 COVER 纠偏回 ORIGINAL；`AutoOriginalityResolver` 加 `MIN_PLATFORM_VOTES=2`；MV `fuseOriginality` 不覆盖已有 ORIGINAL。
24. **切歌时间修正（2026-11-02）**：`slowStartGraceMs` 以剩余预算为上限、耗尽为 0，不再硬等 1.5s 拖到 6s；全局预算仍 4.5s。
25. **打开应用第一首歌跳过修复**：慢连接宽限（buffering 仍活着继续等），不误判死链。
26. **音源导入/检测提速**：`connectTest` 复用已加载引擎；`ScriptHealthChecker` 改回并发 2；大脚本 500KB 上限防 CursorWindow 崩溃；同名音源去重。
27. **图标更换**：新增自适应图标（渐变紫背景 + 白色音符），解决默认图标丑。

28. **剪辑原唱时长排序（2026-11-03）**：`AudioLink` 新增 `durationMs`（DB v5→v6 迁移）；`PriorityScorer.isShortOriginal` 把短于 90s 的"原唱剪辑/试听版"识别出来，`SourceOrdering` 排序键插入"完整原唱 > 短版原唱"，短版仍高于翻唱；建链时写入 `t.durationMs`，取链时用 rawCache/补搜回填旧数据。
29. **B 站兜底误触发修复（2026-11-03）**：兜底门禁收紧——`attemptedAny>0` 不再绕过门禁，只有慢轮真实跑满 2 轮仍无可播才允许 B 站兜底；`attemptedAny` 语义改为"真正尝试起播"（移到 `playResolved` 内部）；慢轮 `resolveAllPlayable` 探测超时不再丢源（超时交给上层起播验证），弱网/首包慢不再误判失效。
30. 版本号更新为 `0.13.52 / 90`。

31. **相对时长剪辑原唱判定（2026-11-03）**：`PriorityScorer.isShortOriginal` 增加组内参考时长；小于 90s 绝对判短，或比组内最长原唱短 ≥20s 且不足参考 90% 判短。`SourceOrdering` 排序层级改为“原唱层 → 完整原唱 > 剪辑原唱 → 分数/音质”，解决无损剪辑原唱压过完整 320K 原唱的问题。
32. **切歌兜底复核收紧（2026-11-03）**：B 站兜底必须真实跑满 2 轮慢轮且无可用源；慢轮探测超时不再直接丢源，交给起播阶段验证，减少弱网误判。
33. 版本号更新为 `0.13.53 / 91`。

34. **车机按键扩展（2026-11-03）**：MediaSession 播放器显式暴露 ±10s 快进/快退、循环模式与随机模式命令；±10s 转发到 `PlayerController.seekForwardMs/seekBackMs`，循环/随机命令走应用侧播放模式（列表/单曲循环/随机），避免伪造多窗口 timeline。
35. 版本号更新为 `0.13.54 / 92`。

36. **车机真实歌单（2026-11-03）**：`QueueAwarePlayer` 改为真实 Media3 playlist：应用队列映射为占位窗口，车机可读取完整列表；当前窗口在解析/本地/B站兜底/MV 成功后替换真实 URI。切歌仍走 `PlaybackCoordinator`，不覆写 timeline 三个高风险方法；播完窗口暂停，续播仍由应用队列接管。`stopAndClear` 保留 playlist 只停播，避免车机列表被清空。
37. 版本号更新为 `0.13.55 / 93`。

38. **剪辑/DJ 过滤 + 一键拉黑（2026-11-04，方案 A）**：新增 `ClipNoiseDetector` 关键词识别（DJ版/Remix/剪辑/Live/伴奏/KTV 等），命中链接排序沉底（完整版之后、翻唱之前）；`audio_link` 新增 `blacklisted` 列（DB v7），音源列表每行加「拉黑/解除拉黑」按钮，拉黑永久生效、排序/取链先过滤（`SourceOrdering` 头部 `filterNot { blacklisted }`）；`PlaybackCoordinator` 新增 `blacklistLink/unblacklistLink`。
39. **切歌门禁/起播空窗修复（2026-11-04）**：B站兜底门禁从"必须跑满 2 轮慢轮"放宽为"候选真的一条不剩即可兜底"（`tried.isEmpty() || slowRoundsRun >= 2`），弱网下慢轮吃光预算导致起播等待不足而跳歌的问题收敛；`awaitStartWithin` 增加 500ms 空窗保护（epoch 未进入本次尝试时不立即判失败）。
40. 版本号更新为 `0.13.56 / 94`。

41. **车机列表同步不打断播放（2026-11-09）**：车机请求整队 `setMediaItems` 时不再 `stop()+clearMediaItems()+addMediaItems()` 重建 delegate；若 delegate 当前窗口带真实 URI，会原样保留该窗口与播放位置，其余窗口映射为车机占位。占位窗口只在仍无真实 URI 时才允许被 `replaceMediaItem` 换成解析结果，避免车机列表刷新时杀死正在播放的真实流、造成进度不同步或异常暂停。应用侧 `PlaybackQueue.items/currentIndex` 变化现在也会主动增量同步 delegate，车机列表不再滞后于手机队列。
42. **车机占位窗口崩溃与增量同步修复（2026-11-09）**：ExoPlayer 的 `DefaultMediaSourceFactory` 不接受无 URI 的占位 `MediaItem`，设备级回归已复现 `checkNotNull` 崩溃。`MvAwareSourceFactory` 现在为无 URI 占位窗口返回 5 秒 `SilenceMediaSource`，保留可被 ExoPlayer 管理的占位窗口，后续解析成功仍可替换为真实 URI。应用侧队列数量变化改为只增删占位窗口；只有缩减且包含真实 URI 时才允许重建，且正在播放的真实窗口不会被占位下标刷新覆盖。
43. **播完异常暂停修复（2026-11-09）**：移除 `pauseAtEndOfMediaItems=true`；真实车机歌单配合该开关会在窗口结束时暂停，拦截应用侧 `PlayerController.ended → PlaybackCoordinator.onTrackEnded` 的正常自动续播。应用队列切歌仍由协调器统一接管。
44. **切歌竞态同步修复（2026-11-08/09）**：`PlaybackCoordinator.playInternal` 在 `stopAndClear()` 后立即同步 `lastStartEpoch`，旧链在后续等待/失败分支能立即判定已被新链取代，不再误判超时并连锁 `autoSkip`。
45. **非经典原唱降级修复（2026-11-08/09）**：`ClipNoiseDetector` 中文关键词使用 `\uXXXX` 转义避免源码编码损坏；DJ/Remix/剪辑/Live/伴奏等命中项排序沉底，英文词与词边界正则防误伤；`audio_link.blacklisted` 持久拉黑过滤保留。
46. 版本号更新为 `0.13.63 / 101`。
47. **应用起播保留车机整队（2026-11-09）**：`playUrl/playMv` 与 `QueueAwarePlayer.setMediaItem` 从“重置整个 delegate”改为“替换当前窗口”；应用切歌、切源和 MV 切换时不再把车机真实歌单缩回单窗口。同尺寸队列变化时，正在播放的真实 URI 窗口移动到手机队列目标下标，移动后继续按新下标排除替换，避免旧位置被误换成占位。仪器回归新增 `playingUrlKeepsCarPlaylistWindows` 和 `sameSizeQueueMovesLiveWindowToTargetIndex`。
48. **车机队列增量同步修复（2026-11-10）**：队列/下标变化全部接入 `syncDelegatePlaylist`，并在 delegate 仅有一个非空 URI 真实窗口时使用 `replaceMediaItem` 交换，避免 `moveMediaItem` 触发 `PLAYLIST_CHANGED` 整队过渡。`SilenceMediaSource` 占位的空 URI 不再被误判为真实播放窗口；同尺寸换窗口先 seek 到目标、再替换旧窗口占位和目标窗口真实 URI，修复车机下一首后元数据短暂可见又空白。同步结束记录当前 URI、`playWhenReady` 与 suppression，便于真机排查连车机无声。

## 当前验证

- 全量单测 `:core-domain:test :core-script:test :app:testDebugUnitTest` BUILD SUCCESSFUL。
- `:app:assembleDebug` 成功，`YinYue-v0.13.54.apk` 生成。
- `v0.13.55` 全量单测与 `:app:assembleDebug` 成功，`YinYue-v0.13.55.apk` 已生成；车机歌单需实际投屏复核列表数量与点击续播。
- `v0.13.56` 全量单测与 `:app:assembleDebug` 成功，`YinYue-v0.13.56.apk` 已生成；`ClipNoiseDetectorTest` 覆盖 DJ版/Remix/剪辑/Live 命中与正常完整版不误伤。
- `v0.13.63` 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL。
- `v0.13.63` 车机同步回归测试 `CarPlaylistSyncTest`、`QueueAwarePlayerGuardTest`、`MvPlaybackRequestTest` 通过。
- `v0.13.63` 干净构建 `build-apk.ps1` 成功，`YinYue-v0.13.63.apk`（约 29.3 MB）已生成。
- `v0.13.63` Android 14 模拟器（Pixel 5 API 34）连续两次冷启动均成功，进程分别存活 20s/15s，`logcat -b crash` 无记录。
- `v0.13.63` 设备级 `:app:connectedDebugAndroidTest` 通过（7 tests on yinyue-smoke(AVD) - 14）。
- `v0.13.63` 设备级车机队列回归通过（10 tests on yinyue-smoke(AVD) - 14）：3 窗口队列可见、整队刷新/队列增长/下标变化均保留真实 URI 窗口；无 URI 占位窗口崩溃已由 `SilenceMediaSource` 修复。
- `v0.13.63` 补充车机整队回归通过（12 tests on yinyue-smoke(AVD) - 14）：应用侧 `setMediaItem` 只替换当前窗口；整队刷新保留 live，同尺寸下标变化时 live 移动到手机目标下标。
- `v0.13.64` 定向单测通过；车机队列同步仪器回归 `CarPlaylistSyncInstrumentedTest` 5/5 通过。
- `v0.13.64` 干净构建 `build-apk.ps1` 成功，`YinYue-v0.13.64.apk`（约 29.3 MB，SHA-256 `E95A4417A6FB7700925C020D9DB9660FD05A2077C157B3573F4B4EB3BD428A58`）已生成。
- 本地代码审计补充：车机 `seekTo(windowIndex, positionMs)` 忽略 `positionMs`；`SourcePreflight` 预缓存 URL 与后续播放 URL 可能不一致；`PlaybackStartWaiter` 的 `buffered > 0` 成功判定在停止/异常状态可能误判；旧链接非经典版本降级依赖 `musicInfoJson.name`，缺失时排序降权不生效。
- 真机日志采集脚本 `collect-device-logs.ps1` 已就绪并模拟器验证：可保存设备列表、`YY-*` 诊断日志、crash 缓冲和应用内 `crash_last.txt` 检查结果。
- 车机连接、整队列表读取、车机切歌、手机进度一致性、连车机暂停和启动连续闪退仍需真机/车机日志验证；模拟器无车机投屏协议，只能覆盖启动与本地数据层。
- 模拟器启动无闪退，健康检测 4ms 完成（复用已加载引擎）。
- 数据库验证：`musicId=1`（晴天/周杰伦）链接 `priorityScore=141` 原唱排前、`41` 翻唱排后。
- 搜索 UI 验证：《勇气》搜索结果显示"原唱"标签。
- 模拟器测试脚本源全失败属预期（假数据非真实源），真源端到端已通过 `RealSourceEndToEndTest` 验证。
- `:app:assembleDebug` 成功。
- `aapt dump badging` 确认 `versionCode=76`、`versionName=0.13.38`。
- 雷电模拟器安装成功并启动成功。
- 批量探测全失败场景已触发；宿主机验证候选 URL、GitHub API 与下载镜像可达，当前为脚本运行/解析判定问题，已在 `SourceBatch` 增加失败摘要定位。
- `v0.13.40` 模拟器实测：批量探测开始后日志确认候选 300 个、五平台元数据齐全；健康源从 0 提升到 17 个以上，部分源继续真实解析/直链探测中。
- `v0.13.41` 无脚本源兜底实测（梁静茹《会呼吸的痛》）：
  - 音源候选 4 条全部失败后进入 B 站兜底。
  - MV 搜索命中 `BV1weTjzSEKa`，直链解析约 389ms。
  - 请求头修复后起播成功，候选失败到兜底起播约 970ms。
  - 无 `YY-SKIP`，未自动跳下一首。
- `v0.13.41` 脚本源主链路实测（同一首歌）：
  - 竞速解析 81ms → kw，起播 1812ms。
  - 跳切换歌竞速 59ms → kw，起播 737ms。
  - 无 B 站兜底、无 `YY-SKIP`。
- 全量单测：`:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL。
- `v0.13.42` 模拟器实测：
  - 启动后自动检测 1 个启用源，日志 `ScriptHealth check done ok=1 failed=0`。
  - 音源管理页点击“检测全部”，UI 提示“检测完成：全部 1 个音源正常”。
  - 源卡片保持“连通性：正常”。
- `v0.13.42` 模拟器实测补充：
  - 重启后自动检测日志 `ScriptHealth check start count=1` → `ok 1010🎵音源` → `check done ok=1 failed=0`。
  - 音源管理页手动点击“检测全部”，UI 提示“检测完成：全部 1 个音源正常”。
  - 源卡片保持“连通性：正常”。
- 全量单测：`:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL。
- `aapt dump badging` 确认 `versionCode=80`、`versionName=0.13.42`。

## 待观察

- 旧 pdone 四个源在当前网络下仍失效，属外部源接口/域名问题；UI 已保留推荐活跃源路径。
- 抖音兜底导入仍是后续独立收敛项。
- 批量探测已从全失败恢复为真实筛选；剩余失败多为脚本自身接口失效、需密钥、返回非法链接或外网连通性波动，属正常淘汰过程。
