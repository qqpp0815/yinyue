# 项目状态

## 当前版本

- 源码版本：`v0.14.31`
- `versionCode`：`169`
- 最新调试包：`app/build/outputs/apk/debug/YinYue-v0.14.31.apk`（29,536,045 字节）
- APK SHA-256：`cdb7a7bd74e93713d3d8a3fe8fccbd5bb802dc0b65471fabbc834220217169fd`
- 构建：`:app:assembleDebug :app:assembleDebugAndroidTest` BUILD SUCCESSFUL；
  单测 646 例全绿（app 518、core-domain 94、core-script 34，0 失败 / 0 跳过）
- `v0.14.31/169` **连续 3 轮全量回归全部通过**（每轮：全量单测 + `emulator-5554` 全量 48 项
  instrumentation，同时开启 `yy.smoke.realNetwork=true` 与 `yy.stress.realNetwork=true`）：
  轮 1 单测 22.5s / 设备 122.6s `OK (48 tests)`；轮 2 3.0s / 125.9s `OK (48 tests)`；
  轮 3 2.8s / 126.8s `OK (48 tests)`。证据 `full169-3rounds-status.txt`、
  `full169-round{1,2,3}-{unit,console}.txt`、`device-logs/full169-round{1,2,3}-5554.logcat.txt`
- `v0.14.31/169` 三轮日志指标：`Timed out waiting=0`、`YY-SKIP=0`、`FATAL EXCEPTION=0`、
  `播放停滞=0`
- `v0.14.30/168` 三轮全量回归全部通过（48 tests ×3，证据 `full168-*`）
- `v0.14.29/167` 三轮全量回归全部通过（48 tests ×3，证据 `full167-*`）
- `v0.14.28/166` 三轮全量回归全部通过（48 tests ×3，证据 `full166-*`）
- `v0.14.27/165` 三轮全量回归全部通过（48 tests ×3，证据 `full165-*`）；压力场景
  `生效音源 7`、`压力队列 10 首` 每首 `[kg,kw,mg,tx,wy]`、`INSTANT_UI`+`FOCUS_LOSS` 均触发
- `v0.14.26/164` 三轮全量回归全部通过（46 tests ×3，证据 `full164b-*`）；首轮 full164 轮 1
  失败 1 项为系统媒体键 `STOP` 外部事件，轮 1 单独复跑通过（证据 `full164-*`）
- `v0.14.25/163` 三轮全量回归全部通过（46 tests ×3，证据 `full163-*`）
- `v0.14.22/160` 三轮全量回归全部通过（46 tests ×3，证据 `full160b-*`）
- `v0.14.21/159` 首轮三轮回归里轮 3 曾失败 1 项：`MultiSourceStressDeviceTest` 的
  「自然续播#0」耗时 **5036ms > 5000ms**（超 36ms）。日志链为 `ENDED → 竞速 85ms(tx 冠军) →
  冠军起播等待超时 2.5s → 亚军 tx 218s 被时长剔除 1.4s → kw 成功`，慢轮全程未参与；
  单独复跑该用例 `OK (1 test)` → 判为外部网络抖动，非代码回归
- `v0.14.20/158` 三轮全量回归全部通过（46 tests ×3，证据 `full158-*`）
- `v0.14.19/157` 真机实测（`log/runtime_log (2).txt` 23:37–23:40）：两项新逻辑首次在真机
  触发并生效——`运行期时长共识纠正基准：232s → 254s（实测 kw=254s, wy=254s）「相见恨晚」→ 当前流放行`
  （下一轮同曲 1.2s 直接通过），`慢轮接入提前预热` 4 次
- 上一版 `v0.14.17 / 155` 的连续 3 轮全量回归（每轮 46 项）全部通过，证据见 `full155-*`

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
49. **车机四类问题收敛（2026-11-28 ~ 2026-12-05）**：
    - 连切：`rapidSwitching` 以上上手势为锚点、3s 窗；首次切歌不进入连切，单测钉住 1.2s/2.999s/3s 边界。
    - B 站兜底：`fallbackGateDecision` 要求慢轮跑满 2 轮或候选已全部真实尝试；兜底失败不再提前 `stop()`，避免车机显示下一首却被停止。
    - 结尾提前停止：`onTrackEnded` 用播放器实际时长判定提前结束；尾部停滞死区基准改为实际时长优先（`tailDeadZoneBase`），修复声明时长偏长时「剩 ~2s 被当死区直接切歌」。
    - 播放键变停止：补 `MediaButtonReceiver` 声明，使车机/耳机媒体键可路由到本服务；`QueueAwarePlayer.play()` 空队列时走 `resumeRecentPlayback`（play_record 最近一曲 → 应用侧播放链）；`stopAndClear` 后 IDLE 态也纳入媒体键恢复口径。
50. **在线脚本导入镜像修复（2026-12-05）**：`ScriptManager.scriptDownloadCandidates` 旧实现首选 jsDelivr 地址缺少 `@branch` 必然 404，且首个候选失败即整条导入失败。现改为「原始地址 → gh-proxy.com → fastly.jsdelivr@branch → cdn.jsdelivr@branch → ghproxy.net」顺序回退；实测剔除已死镜像 `cdn.statically.io`（连接拒绝）与 `raw.gitmirror.com`（DNS 失效）；总下载预算 40s、单候选 12s。`ScriptDownloadCandidatesTest` 钉住 `@branch` 语法、候选无重复、无缺分支写法。
51. **在途解析复用（第 2 类「大部分触发 B 站兜底」真根因，2026-12-05）**：1010 手机版脚本 `musicUrl` 实测 4.3–8s，而编排是「快速竞速 1.6s → 慢轮 2.7s → 引擎救场 1.6s」三轮，旧实现每轮都从零重启解析并取消，没有任何一轮能跑到结果，日志固定 `winners=0/8` 加满屏 `StandaloneCoroutine was cancelled`。`MusicUrlResolver.resolve()` 改为按 linkId 复用同一在途 `Deferred`，工作跑在独立 `resolveScope`（`SupervisorJob + RaceDispatch.resolveWork`），竞速取消只停止等待、不中止脚本请求；新增 `hasInFlightResolves` / `SourceResolution.hasInFlightResolves`，`PlaybackCoordinator` 增加在途收尾块（当时 `INFLIGHT_SETTLE_MS = 5_500`）；超时对齐为脚本 8s（当时 `RESOLVE_OVERALL_MS / RESOLVE_OVERALL_BUDGET_MS = 8_500`）。**第 84 条已把单链窗口提到 13s、收尾窗提到 8.5s，本条数值仅保留为当时现场。**
52. **超时被误判死链的放大器修复（2026-12-05）**：旧逻辑 `if (attempted && !timedOut) markExpired` 会把脚本超时/取消也写成 `EXPIRED`，5554 实测链接池 52→36→…→4，最终必然「候选 0 条 → 兜底」。现在只有 `explicitFailure`（脚本正常返回但 URL 非法）才 `markExpired`；超时、取消、预算耗尽不再判失效。
53. **协调器自身起播纪元不同步（第 3/4 类核心，2026-12-05）**：`PlayerController.playUrl/playMv` 推进全局 `lastStartEpoch`，但协调器本地未同步，B 站兜底/切源/本地缓存/MV 起播后 `supersededByNewerRequest(lastStartEpoch)` 会把自己判成「已被新请求取代」而静默退出，`switching=true` 永久挂着，后续 ENDED 被 `onTrackEnded` 的切歌守卫吞掉。新增 `adoptOwnStartEpoch(localEpoch, controllerEpoch) = maxOf` 并在 8 处链内起播点同步；`supersededByNewerRequest` 支持注入 controllerEpoch 便于测试，`OwnStartEpochTest` 3 例覆盖。
54. **晚到就绪被误判失败（2026-12-05）**：5554 实测冠军流 2.7s 判超时，但 0.5s 后就 READY（dur=239s）并正常出声，链路仍继续跑兜底，兜底把正在播的正常流替换掉。`awaitStartWithin` 失败后复核同一 URL 状态（`isPlaying || duration>0`，且非 IDLE/ENDED），满足即按成功处理；兜底前再守卫：当前脚本源已在播同一首且非 B 站则跳过兜底。
55. **兜底起播窗口过短（2026-12-05）**：新增 `awaitFallbackStart`，2.5s 后若仍在 buffering 再宽限 2.0s（总 ≤5s），常量 `FALLBACK_START_TIMEOUT_MS=2500`、`FALLBACK_START_GRACE_MS=2000`。
56. **切换窗口静默停摆看门狗（2026-12-05）**：`switching=true` 且非播放非缓冲持续 8s 时断点重竞速（≤2 次），耗尽则 `pauseKeepItem()` + `exhausted`，保留条目可点播放恢复，绝不 STOP 成 `STATE_NONE`。测试中发现并修复次生缺陷：停摆计时未按歌曲重置，会把新歌误判停摆并重播旧曲、把队列下标拉回并吃掉一次 NEXT（5554「三连 NEXT 净推进 2」）；现按 `silentStallMusicId` 重置，并要求 `!supersededByNewerRequest` 且当前队列项就是该 Audio 才允许重播。
57. **非音频伪直链拦截（2026-12-05）**：`MusicUrlResolver.isPlausibleUrl` 增加扩展名黑名单（`.apk/.zip/.jpg/.html/.json` 等），5554 日志出现过 `.apk` URL 被判可播、白吃一轮预算并触发兜底。
58. **解析调度器隔离（2026-12-05）**：在途解析最初放共享 `Dispatchers.IO`，长期占用线程挤掉竞速 worker，设备用例 `concurrentRaceOrchestrationsDoNotBlockEachOther` 失败（`[null, r2]`）。新增 `RaceDispatch.resolveWork` 专用 4 线程池（`YY-ResolveWork`），`MusicUrlResolver.resolveScope` 改用它后三台 36/36 全绿。
59. **兜底准入审计（2026-12-05）**：`PlaybackCoordinator.lastFallbackAudit` 与日志 `兜底准入审计：tried=X/Y slow=N starved=... settle=N finished=A/B`，用于区分「真实无源合规兜底」与「编排误触发」。
60. **基准被链接池双向佐证（第 2 类「大部分触发 B 站兜底」收口，2026-12-05）**：实体聚合/官网查找表可能被同名翻唱污染（《勇气》87s、《晴天》249s），旧口径只在「基准短于池主导 90%」时纠正。实测《晴天》池内 265~270s 是完整版主群（28 条池 6 条 / 40 条池 9 条），249s 仅 4~5 条（12.5%~17.9%），249/268 = 92.9% 恰好卡在 90% 阈值外 → 34~35 条正常链接被判「时长不符」→ 候选 0 → 直接 B 站兜底（三台全中）。现改为**按簇比较**：`poolClusterDurationMs` 用 8s 跨度滑窗找最大密度簇（旧 15s 会把 249 并进 265~270 簇、中位数仍是 249），`corroboratedBaseline` 判定「主导簇 ≥1.5× 基准支持度」或「基准仅占全池 <25% 且主导簇严格更多」，两个条件任一成立即采用池主导；反向（池全是 220s 剪辑版、基准 244s）保持原基准，`CorroboratedBaselineTest` 12 例钉住（含 28/40 条真实现场数据）。
61. **候选准备重读晚到校准（2026-12-05）**：候选侧旧实现用 `playInternal` 开头捕获的 `baselineDuration`，后台官网校准（《晴天》249s → 269s）在候选准备期间已落会话表却不生效，候选仍按 249s 裁剪。现候选准备阶段重读 `instantBaseline`（0 网络 0 阻塞），日志 `候选基准更新（校准晚到生效）`；候选侧与起播校验侧共用同一有效基准。
62. **空库补搜等待误触发（2026-12-05）**：旧口径 `validCount==0` 即等待 4s 全平台补搜，但 `validCount` 是基准窗口过滤**之后**的候选数——链接池有 40 条、只是被旧基准整池剔空时也会白等 4s（5554 实测起播 12.2s）。新增 `needsMetadataSearchWait(poolSize, ...)`：只有 `poolSize==0`（库里真的没有链接）才等补搜；池里有链接直接进竞速。
63. **脚本请求超时与晚到结果复用（第 2 类最后一环，2026-12-05）**：1010 手机版单链 `httpGet` 超时 8s、成功后还有 ≤4s 可播放性预检，一次 `musicUrl` 合法上限约 12s；旧 `resolveOnce` 总预算 8.5s、`resolveMusicUrl` 超时 8s，与脚本内部单链超时**同值**，必然在「脚本刚超时、正要换下一条好链」时取消并丢弃结果 → 每轮重发 → 每轮再超时（5554 日志 4~8 条候选全 `脚本请求超时` → B 站兜底）。现 `RESOLVE_OVERALL_BUDGET_MS=13_000`、`SCRIPT_REQUEST_TIMEOUT_MS=20_000`；`LxScriptEngine` 增加同参数**在途去重**（`pendingByKey`）与**晚到结果缓存**（`lateResults`，TTL 60s），超时只停止等待、JS 请求继续跑完并在下一轮直接命中；外部预算取消不再伪装成 `脚本请求超时`（原样抛 `TimeoutCancellationException`）。`LxScriptEngineTest` 新增「超时后晚到的结果被下一次同参数请求复用」。
64. **旧自动续播链把手势下标拉回（第 1 类「连切少切一首」真根因，2026-12-05）**：`playJob.cancel()` 只打断挂起点。5556 实测 ENDED 自动续播（勇气）与用户 NEXT（晴天）同一毫秒进入起播，旧自动链已越过 `ensureActive()`，随后 `syncIndexToAudio(44)` 把用户刚推进的下标从 0 拉回 1 → 那次 NEXT 被吃掉（三连 NEXT 净推进 1 而非 2）。新增 `playRequestSeq` 单调序号，`launchPlay` 每次递增并带入 `playInternal/playMvInternal`，在任何副作用（队列对齐/状态覆写/缓存保护解除）之前比对，不是最新请求即静默退出（日志 `旧起播请求已被取代`）。`OwnStartEpochTest` 新增 3 例钉住序号守卫方向性。
65. **在途解析收尾改为「首条可播即接播」（2026-12-05）**：旧收尾用 `slowRace` 等全部候选落定，4 条链都要跑满 8s 超时（5556 实测收尾 4191ms 仍 0 条可播），随后只靠 1.6s 救场竞速，首曲 11.9s。新增 `SourceResolution.awaitFirstPlayable`：任一条先出可播结果立即接播（5558 实测收尾 4203ms → 可播@tx），工作跑在独立 `SupervisorJob` scope，返回/超时只停止等待，已发出的请求继续跑完并落晚到缓存。
66. **MV 线无人接管补齐（第 4 类，2026-12-05）**：旧 `playMvInternal` 起播等待失败只置 `switching=false`，`BiliClient.resolvePlayUrl` 失败直接 exhausted 返回，播放错误监听对 `musicId<=0` 直接 return，看门狗整体跳过 `mvMode` —— 车机播 MV 解析超时/CDN 拒绝后就是「歌名还在、进度不动、播放键停止态」。现看门狗新增 MV 分支（按 `currentMv.bvid` 重置计时，8s 停摆 → 按 bvid 重解析 ≤2 次 → 耗尽 `pauseKeepItem()` + exhausted），播放错误监听新增 MV 恢复分支，解析/起播失败均走 `MvRecovery.RETRY/GIVE_UP`，换 bvid 清零重试计数；`MvRecoveryDecisionTest` 4 例。
67. **真实网络冒烟用例固化（2026-12-05）**：`app/src/androidTest/.../RealNetworkSmokeDeviceTest.kt` 默认跳过，仅 `-Pandroid.testInstrumentationRunnerArguments.yy.smoke.realNetwork=true` 执行；无脚本时自动导入 1010 手机版，真实搜索落库《晴天》《勇气》，覆盖「起播不落 B 站 / 暂停恢复 / 尾部剩 2s 自动续播 / NEXT 三连逐次前进」。NEXT 断言改为**逐次**校验（净位移 `3 % size` 会掩盖「吃键后被后续按键补回」），日志 `YY-SMOKE ... 轨迹= 1→0 0→1 1→0`。
68. **自动链反向取消用户请求修复（第 1 类最后一条根因，2026-12-05）**：三台冒烟复跑时 5558 首次 NEXT 仍失败（`before=1 after=1 expected=0`）。日志实锤时序：`52.928 ENDED 自动链 → 勇气`、`52.939 用户 NEXT → 晴天`、`52.970 playInternal id=44`、`52.971 队列下标对齐 1 → 2（musicId=44）`——自动链晚到后 `launchPlay` **无条件取消**了用户刚发起的 playJob，再按旧曲 `syncIndexToAudio` 把下标拉回。修复：① `nextTrack`/`previousTrack`/`play`/`playMv` 增加 `expectedUserToken`，系统链在入口快照 `userGestureToken`，令牌变化即整体放弃；② `launchPlay(expectedUserToken)` 在 `playRequestLock` 内完成「令牌复核 + 取消旧任务 + 递增序号」，被接管的自动链不再取消用户请求；③ `nextTrack`/`previousTrack` 的「令牌校验 + `jumpTo` + 入队」放进同一临界区，关闭用户手势插入窗口；④ 顺带修正错误监听/看门狗里的断点重试误走用户手势分支（会清零本轮熔断计数）。`OwnStartEpochTest` 新增 2 例。
69. **竞速设备用例自身线程拓扑修正（2026-12-05）**：`RaceDispatchGuardDeviceTest.concurrentRaceOrchestrationsDoNotBlockEachOther` 把 worker 也 `launch` 在 2 线程 `RaceDispatch.orchestration` 上，两路并发时 worker 抢满 ctl 线程，实测 `[r1, null]`。生产代码的 worker 固定在 `Dispatchers.IO`（`RaceCollector` 内建 workerScope），用例改为 `launch(Dispatchers.IO)` 与生产一致；三台 AVD 3/3 通过，全量仪器回归恢复 37+1 全绿。
70. **过期 ENDED 信号打纪元（第 1 类对称竞态，2026-12-05）**：`PlayerController.ended` 由 `SharedFlow<Unit>` 改为 `SharedFlow<Int>`，`emitEnded()` 在发出瞬间携带 `lastStartEpoch`；`PlaybackCoordinator` 收集端先做 `endedSignalIsStale(endedEpoch, PlayerController.lastStartEpoch)` 判定，过期信号直接丢弃，不再驱动 `onTrackEnded` 去续播上一首。`OwnStartEpochTest` 新增 2 例（同纪元不丢、旧纪元必丢）。
71. **抖动重试晚到重播守卫（第 3 类，2026-12-05）**：5554 实测首曲 `起播 7404ms` → `尾部 seek=267746/269746` → 2 秒前排队的抖动重试在 `08.232` 从 0 重播同一首，冲掉尾部 seek。新增 `jitterRetryStillNeeded(sameTrack, superseded, isPlaying, positionMs)`，判据 `sameTrack && !superseded && !isPlaying && positionMs <= 1_000L`；延时结束先复核，不满足则记 `抖动重试已不需要...` 并跳过。`PlaybackOrchestrationDecisionTest` 新增 4 例。
72. **已起播流被慢轮/在途收尾覆盖守卫（第 3 类，2026-12-05）**：5558 实测冠军 `kw` 判超时后 1 秒内自行 READY 出声，慢轮/在途收尾仍接播晚到的 `kg`，替换正在播的流并冲掉尾部 seek。`playInternal` 新增 `launchedUrls`，`playResolved` 起播时登记 URL；新增纯函数 `launchedStreamSettled(launchedUrls, state)`（当前 URL 已起播且 `isPlaying || durationMs>0`、非 IDLE/ENDED）；慢轮循环入口、在途收尾条件、晚到就绪复核统一复用。`PlaybackOrchestrationDecisionTest` 新增 3 例。
73. **竞速设备用例阻塞式 sleep 清理（测试基础设施，2026-12-05）**：80 个 `Thread.sleep` 在线程取消后仍占用 IO 池约 2.5s，污染后续用例。改为 `CountDownLatch` + `release.countDown()` + `withTimeoutOrNull { join() }`，用例间不再串扰。

74. **车机会话命令快照永不刷新 + 包装层吞事件（第 1 类「连切丢键」双根因，2026-12-05 三 AVD 会话冒烟实锤）**：`MediaController` 连接时缓存一份 `availableCommands`，之后只靠 `onAvailableCommandsChanged` 刷新；车机通常在启动、队列为空时连接，旧实现按 `queue.items` 动态裁剪 NEXT，控制器因此永久缓存「无 NEXT」，`seekToNext()` 在客户端被静默丢弃（日志 `commands=28 hasNext=false`、`Controller isn't allowed to call command= 9`，协调器入口零日志）。修复分三层：① `PlaybackService.carSessionCommands(base)` 无条件暴露 NEXT/PREVIOUS/SEEK_* 等命令，`getAvailableCommands()`/`isCommandAvailable()` 接入；② `QueueAwarePlayer` 自管 listener 列表，注册时套 `CommandRewritingListener` 把底层**原始** 28 条命令事件改写为增强集，再在 `combine(queue.items, currentIndex)` 每次同步后主动 `notifyAvailableCommandsChanged()`；③ **`Player.Listener` 是 Java 接口、方法全是 default，Kotlin `Player.Listener by target` 只生成抽象方法转发，包装层收不到任何回调**（`svc READY pwr=true` 而 `ctl BUFFERING pwr=false`，三台首曲 30s 不起播的根因）。`CommandRewritingListener` 改为显式实现并转发全部 36 个回调，仅 `onAvailableCommandsChanged` 改写为增强集；`javap` 核对字节码含 `onEvents/onPlaybackStateChanged/...`。另补 `wrappedPlayer` 上的原始命令集 watcher，主线程重发增强集，避免底层事件覆盖。证据：会话快照与起播后命令集均为 `commands=30 hasNext=true`；新增设备用例 `wrappedListenerReceivesEventsAndEnhancedCommands` 三台通过。
75. **「晚到就绪」判定过宽（第 3/4 类弱网根因，2026-12-05 会话冒烟实锤）**：`launchedStreamSettled` 旧口径 `isPlaying || durationMs>0` 把「BUFFERING + 时长已解析 + buffered=0 + 未出声」当成已就绪，链路随即放弃后续候选/兜底，而流其实还没出首包——用户看到「播一半停止 / 播放键变停止键」。现改为与起播成功同一口径 `playbackStartSucceeded(...)`：真正出声、或 READY 且时长已知、或缓冲已推进（buffered>0）才算就绪；慢轮入口、在途收尾、晚到就绪复核三处统一复用。`PlaybackOrchestrationDecisionTest` 新增 2 例（缓冲中时长已知但首包未到 = 未就绪；首包已到 = 已就绪）。
76. **用户暂停被误判为静默停摆（第 3/4 类根因，2026-12-05 三 AVD 实锤）**：5558 实测 `尾部 seek=267792` 后 0.5s 被重竞速链拉回 `180ms`，尾部 ENDED 永不发生。根因是切换窗口看门狗只判「switching + 非播放 + 非缓冲」，用户暂停/恢复造成的 READY + `isPlaying=false` 被当成停摆并触发断点重播。修复：`PlayerUiState` 新增 `playWhenReady` 并在事件、`playUrl/playMv/pauseKeepItem/stopAndClear` 全路径维护；看门狗计时与接管统一走纯函数 `silentStallClockRuns(switching, playWhenReady)`、`silentStallShouldRecover(...)`（音频线与 MV 线共用）。`SilentStallGuardTest` 9 例覆盖。
77. **用户 seek 后旧起播链仍会接播（第 3 类，2026-12-05）**：`playResolved` 入口新增 `supersededByNewerRequest(lastStartEpoch)` 守卫，`seekTo` 走 `supersedeInFlightChains`，用户拖动进度后旧链不得再把播放位置拉回起点。`OwnStartEpochTest` 覆盖纪元推进/过期判定。
78. **兜底覆盖守卫过宽（第 2/3 类次生缺陷，2026-12-05）**：首版只看 URL 身份，把「已死流（IDLE/pos=0/dur=0/未缓冲）」也当成活流，三台因此跳过兜底卡死。现收紧为纯函数 `fallbackWouldOverwriteOwnStream(...)`：身份匹配 **且** 有生命迹象（buffering / isPlaying / pos>0 / READY 且 duration>0）才拦截，死流仍允许兜底。`FallbackOwnStreamGuardTest` 9 例（含「死流允许兜底」「READY 暂停禁止兜底」）。
79. **脚本伪直链按扩展名 token 拦截（第 2 类，2026-12-05）**：`isPlausibleUrl` 旧实现只判「路径以 `.apk` 结尾」，而 1010 手机版实锤脏链形如 `.../x_qirui.apk&type$convert_url_with_sign&user$0`，扩展名后仍挂参数 → 被判可播 → 起播 3s 超时（`buffered=0`）→ 白吃一轮预算并滑向兜底。改为按扩展名 token 正则匹配（要求扩展名后是 URL 分隔符或结尾）。**二次修正（同日 5554 实锤）**：边界集合里曾误含 `.`，而正则中未转义的 `.` 是通配符，会把 kw 正常 mp3 直链参数里的 `_qirui.apk&type$` 子串误判为扩展名结尾 → 好链被白剔。边界集合去掉 `.` 后 `MusicUrlPlausibilityTest` 6 例覆盖：脏链拒绝、真实音频 / B 站 m4s / 无扩展名 CDN / `apk_theme/song.mp3` / 参数含 apk 子串的正常链全部按预期。
80. **剔除错版本流后 `switching` 不收口（第 3 类「尾部剩 2s 停止」真根因，2026-12-05 5554 复现）**：tx 返回 60s 剪辑版被 ±5s 时长校验剔除，但这条流**已经在放**；`playResolved` 返回 false 后整条链继续跑慢轮/兜底，`switching` 始终为 true。用户拖到 58s/60s 自然播完时，`onTrackEnded` 被「切歌进行中」守卫直接吞掉（日志 `ENDED 信号被忽略：切歌进行中（switching=true）`），车机显示下一首被停止。修复：① 剔除分支若本链 URL 仍是当前流且 `playbackStartSucceeded` 为真，立即收口 `switching=false`，让尾部 ENDED 正常续播；② 终态分支新增 `ownStreamHasProgress` 守卫——本链流仍在出声或已有播放进度时绝不 `pauseKeepItem`/autoSkip，只交还 ENDED；用户暂停在起点（pos=0）仍允许落终态。`OwnStreamProgressGuardTest` 4 例钉住。
81. **大版本号升级（2026-12-05）**：车机四类问题（连切丢键、B 站兜底误触发、尾部剩 2s 停止、播一半停止/播放键变停止）在本轮全部定位到确定性根因并修复，测试规模从 38 台设备用例扩到 42、单测 537 → 568（第 84 条补充后为 570）。按大版本发布：`0.13.97 / 137` → **`0.14.0 / 138`**（`versionName` 进入新次版本号，`versionCode` 继续 +1）。
82. **车机队列用例并发 flake 消除（测试基础设施，2026-12-05）**：`QueueAwareSessionRoutedSetMediaItemInstrumentedTest` 的两条 live 直链断言在 `setMediaItems` 后立即读取，三台并发跑时会被队列同步 collector 的主线程快照抢先（`expected:<live> but was:<>`，单跑必过）。改为 `awaitLiveUriAt` 条件轮询（≤10s），判据不变、不再假红；该测试类三台 8/8 通过，完整仪器回归恢复 42+1 全绿。
83. **用户 seek 后旧链退出留下 `switching` 残留（第 3 类最后一环，2026-12-05 5556 复现）**：`seekTo` 会推进全局纪元作废在途链，旧解析链在「本链已被新请求取代，退出（在途收尾分支）」处直接 `return`，但 `switching` 仍为 true；随后**当前曲自然播完**，`onTrackEnded` 被「切歌进行中」守卫吞掉（日志：`seek 58029/60029` → `自然过渡 @60029` → `ENDED 信号被忽略`），用户看到尾部停住。修复：`onTrackEnded` 在切换窗口内增加 `endedDuringSwitchIsRealTail(switching, sameTrack, blankPlaceholder, endedPosMs, durationMs)` 判据——同曲 + 非占位 + 时长已知 + 停止点 ≥90% 即视为真播完，先收口 `switching=false` 再走正常续播；占位项 ENDED 回声与中途断流仍按原口径忽略。`OwnStreamProgressGuardTest` 增至 6 例覆盖。
84. **解析单链窗口仍是 8.5s，脚本合法耗时被提前截断（第 2 类最后一环，2026-12-05 5558 复跑实锤）**：`resolveOnce` 的 `withTimeoutOrNull` 仍取 `RESOLVE_OVERALL_MS = 8_500`，而 1010 手机版单链 `httpGet` 超时 8s + 可播放性预检 ≤4s，合法耗时上限约 12s。5558 连切回《晴天》时 5 条候选全部在 8.5s 被判超时（`Timed out waiting for 8500 ms`、`tried=0/5`、`finished=0/5`），随后连续两次落 B 站兜底。修复：单链窗口改为 `RESOLVE_OVERALL_BUDGET_MS = 13_000`；在途收尾窗 `INFLIGHT_SETTLE_MS` 从 5.5s 提到 8.5s，覆盖「竞速 1.6s + 慢轮 6s」之后的剩余脚本时间。新增 `ResolveBudgetCoverageTest` 2 例钉住两个不变量（窗口 ≥12s、收尾窗 ≥竞速+慢轮后剩余）。
85. **单链窗口仍短于脚本真实最坏耗时（第 2 类最后一环，2026-12-05 严格冒烟 r20 5554 实锤）**：1010 手机版 `getUrl` 的耗时不是「一条链 8s + 预检」，而是**首批 `concurrent=3` 条并发各 8s，全部失败后再串行跑剩余链路（每条又 8s），最后才对成功链做 ≤4s 预检**，合法上限约 20s。r20 现场：6 条候选在 13s 整同时 `Timed out waiting for 13000 ms`、`tried=0/6`，随后落 B 站兜底；同一时刻 DNS 刚从 `terrno=62` 恢复（`13:27:18.47–31.45`），串行兜底链本该在 ~13.2s 出结果，恰好被 13s 窗口切掉。修复：`RESOLVE_OVERALL_BUDGET_MS` 13s → **20s**，`SCRIPT_REQUEST_TIMEOUT_MS` 20s → **24s**（必须大于单链窗口，编排放弃等待后脚本仍能跑完并登记 `lateResults`）；`INFLIGHT_SETTLE_MS` 8.5s → **15.5s**，覆盖竞速+慢轮后的剩余脚本时间。`ResolveBudgetCoverageTest` 增至 3 例（窗口 ≥20s、收尾窗 ≥剩余、脚本请求超时 > 单链窗口）。

87. **用户手势后旧曲 ENDED 冒充新纪元（第 1 类连切残留竞态，2026-12-19 真实网络日志审计）**：`supersedeInFlightChains()` 在用户 NEXT/点歌时立即推进 `lastStartEpoch` 以作废旧失败链，但旧曲此时仍安装在播放器上；旧 `emitEnded()` 用 `lastStartEpoch` 标记 ENDED，导致旧曲在切歌解析窗口内发出的 ENDED 携带新纪元，绕过 `endedSignalIsStale` 触发自动续播覆盖用户选择。修复：`emitEnded()` 改用 `_state.value.epoch`（真正的已安装流纪元），并新增单测钉住 `supersedeInFlightChains()` 不得改动 `_state.epoch`。
88. **时长校验剔除错版本流后“后来就绪”提前收口（第 3 类/错版本，2026-12-19 真实网络冒烟日志实锤）**：tx 60s 剪辑版起播后被 ±5s 校验剔除，慢轮入口 `launchedStreamSettled(launchedUrls, state)` 仍把这条已剔除但仍在播放的流当作“已试流后来就绪”，立即提前收口（日志 3ms 后 `慢轮已试流后来就绪，停止继续接播` 且 `linksSummary` 为空），跳过正确源重试。修复：`playInternal` 维护 `durationRejectedUrls`，`launchedStreamSettled(..., rejectedUrls)` 拒绝已剔除 URL；慢轮入口、在途收尾/接播守卫、兜底门禁与终态 `ownPlaying` 统一排除已剔除流，避免“假就绪”抢占正确源/兜底。`CandidateBootPolicy` 同步；`PlaybackOrchestrationDecisionTest` 新增 2 例（已剔除流不算就绪 / 剔除其它流不影响合法流）。
89. **真实网络冒烟起播门禁补强（2026-12-19）**：`RealNetworkSmokeDeviceTest` 新增 `awaitStarted(targetMusicId, stage, timeoutMs)`，要求目标曲 `nowPlaying.musicId`、`switching=false`、`isPlaying=true`、`currentUrl` 与 `linksSummary` 非空，避免尾部续播和 NEXT 循环被旧曲 `isPlaying=true`/旧 `linksSummary` 提前满足；逐曲 `assertScriptSource` 增加 `linksSummary` 非空断言。

## 当前验证

- `v0.14.18/156` 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：
  **598 例**（app 470、core-domain 94、core-script 34），0 失败 / 0 跳过（新增
  `RejectedUrlGuardTest` 3 例钉住「被剔除流不得继续冒充已收口在线」）；`:app:assembleDebug` 与
  `:app:assembleDebugAndroidTest` 成功；APK `YinYue-v0.14.18.apk` 29,503,277 字节，
  SHA-256 `08FFCE85673BD1E05CC27BF759280A4160DC201DDF5019E8BAF52F298FEB9885`。
- `v0.14.18/156` 模拟器 `emulator-5554` 全量设备回归（`am instrument`，`yy.smoke.realNetwork=true`
  与 `yy.stress.realNetwork=true`）：**46 tests OK，0 failed，307.576s**；其中真实网络冒烟未跳过，
  首曲 `kw@128k` 起播 3.3s、`尾部 seek=267792/269792` 后自动续播「勇气」、轨迹 `1→0 0→1 1→0`，
  全量日志 `B站兜底：开始=0` / `Timed out waiting=0` / `YY-SKIP=0`。
- `v0.14.2/140` 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：**580 例**（app 453、core-domain 94、core-script 33），0 失败 / 0 跳过；`:app:assembleDebug` 与 `:app:assembleDebugAndroidTest` 成功；APK `YinYue-v0.14.2.apk` 29,486,893 字节，SHA-256 `53E86C016830D93B0C959224DE4D66E7020DFE497BF74B5EAB31CE8FE0349231`，`aapt2 dump badging` 确认 `versionCode=140 / versionName=0.14.2`。
- `v0.14.2/140` 模拟器 `emulator-5554` 设备回归（直接 `am instrument`，带 `-e yy.smoke.realNetwork true`）：**42 tests OK，0 failed，57.788s**；`RealNetworkSmokeDeviceTest` 实际执行未跳过（证据 `device-v0142-all.txt`、`device-v0142-filtered.txt`、`device-v0142-smoke-summary.txt`、`device-logs/device-v0142-5554.logcat.txt`）。
  - 冒烟观察：首曲 `4306ms` 起播脚本源 `kw@128k`（`links=kw@128k`）；尾部 `seek=266355/268355` 后自然播完并自动续播「勇气」；三连 NEXT `1→0 0→1 1→0` 逐次推进；未触发 B站兜底（日志仅有门禁跳过记录）。
  - 外部网络本轮抖动：《勇气》解析多次超时/失败，`kw 268s`、`tx 218s` 均被 ±5s 校验相对查找表 `237s` 剔除；列为后续观察项（核对该曲各平台实际时长/可用性）。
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
- `v0.14.0/138` 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL（**573** 例：app 447、core-domain 94、core-script 32；0 失败 / 0 错误 / 0 跳过）。
- `v0.14.0/138` 三台 AVD 常规仪器回归 `:app:connectedDebugAndroidTest`：每台 42 执行 + 1 跳过（真实网络冒烟 opt-in），**0 失败**（5554 / 5556 / 5558；clean 构建后复跑 `BUILD SUCCESSFUL in 1m 30s`）。新增 `QueueAwareSessionRoutedSetMediaItemInstrumentedTest.carSessionCommandsAlwaysExposeNextAndRefreshOnQueueChange` 钉住「空队列也必须有 NEXT + 队列变化主动重发命令集」，以及 `wrappedListenerReceivesEventsAndEnhancedCommands` 钉住「包装层必须转发 Java default 回调」；四类问题的 `RapidNextDeviceTest`、`MediaKeyResumeDeviceTest`、`CarSeekPositionDeviceTest`、`DurationOwnershipDeviceTest` 均在本次三台回归中实际执行通过。
- `v0.14.0/138` 三台 AVD 真实网络冒烟（`RealNetworkSmokeDeviceTest` + `yy.smoke.realNetwork=true`）全绿，最终代码：
  - 连切：三台均 `NEXT 三连 size=2 轨迹= 1→0 0→1 1→0 净推进=1（逐次校验已通过）`。
  - 兜底：按冒烟用例自身时间窗统计（最后一次 `冒烟开关 yy.smoke.realNetwork=true` 到该轮 `NEXT 三连`），三台 `B站兜底：开始` 均为 **0**；起播链接均为脚本源直链（kw / kw / kg）。`MediaKeyResumeDeviceTest` 的离线兜底日志在冒烟窗口之后，不计入。
  - 尾部：`尾部 seek=266355/268355`（5554、5556）、`267792/269792`（5558）→ 自然播完 → 自动续播并进入播放态，未出现「下一首被停止」。
  - 起播耗时（最终一轮）：5554 `10033ms（kw）`、5556 `5508ms（kw）`、5558 `8858ms（kg）`。
  - 证据目录：`device-logs/smoke-r4-v01397/`、`device-logs/smoke-r6-v01397-clean/`（三台 logcat）；`device-logs/smoke-r4-v01397-console.txt`、`device-logs/smoke-r6-v01397-clean.txt`。
- `v0.14.0/138` 清理诊断日志后的复跑（`smoke-r6`，最终交付代码）：三台再次全绿，连接快照与起播后命令集均为 `commands=30 hasNext=true`；轨迹 `1→0 0→1 1→0`；尾部 `seek=267792/269792`、`266355/268355` 后自然续播；本轮日志无 `.apk` 伪直链。
- `v0.14.0/138` 最终产物复跑（`smoke-r8`，与交付 APK 同一份代码）：三台 1/1 通过、0 失败；起播源为 kw/kw/mg（5558 直接命中 `mg@128k`）；三台 `commands=30 hasNext=true`，轨迹 `1→0 0→1 1→0`；尾部 `266355/268355`、`267792/269792` 后 `ENDED pos≈dur` 并自动续播；冒烟窗口内 `B站兜底：开始` 为 0（日志中的 3 条兜底均来自 11:04 的 `MediaKeyResumeDeviceTest` 媒体键恢复用例）。证据目录：`device-logs/smoke-final-r8/`。
- `v0.14.0/138` 第 3 类回归与修复（`smoke-r9` 失败 → `smoke-r10` 通过）：r9 中 5554 复现「尾部 seek=58029/60029 后停止」，日志给出确定根因——tx 60s 剪辑版被时长校验剔除但仍在播放，`switching` 未收口，`ENDED 信号被忽略：切歌进行中（switching=true）`。修复后 `smoke-r10` 三台全绿；随后连续三轮真实网络冒烟 **9/9 全绿**（每轮三台 1/1、0 失败），5554 尾部走 `ENDED pos=269681/269792` → 自动续播「勇气」。证据目录：`device-logs/smoke-r9-fail/`（失败现场）、`device-logs/smoke-r10/`。
- `v0.14.0/138` 第 3 类补完（`smoke-r12` 失败 → 修复后连续四轮 12/12）：r12 中 5556 再次复现 `seek=58029/60029` 后停止，根因是**用户 seek 推进纪元 → 旧链在「已被取代」分支直接退出、`switching` 残留**，随后当前曲自然播完被「切歌进行中」守卫吞掉。新增 `endedDuringSwitchIsRealTail` 判据（同曲 + 非占位 + 时长已知 + ≥90%），修复后连续四轮真实网络冒烟 **12/12 全绿**。证据目录：`device-logs/smoke-r12-fail/`。
- `v0.14.0/138` 解析窗口修复后的连续五轮真实网络冒烟（`smoke-r13` / `r14` / `r15` / 增量构建 `smoke-final` / clean 构建后 `smoke-post-clean`）**15/15 全绿**：每轮三台 `B站兜底：开始` 均为 **0**、`Timed out waiting for 8500` 均为 **0**、`commands=30 hasNext=true`、轨迹 `1→0 0→1 1→0`、尾部 `seek≈dur-2000` 后 `ENDED pos≈dur` 自动续播。证据目录：`device-logs/smoke-r13-2026-12-05/`、`device-logs/smoke-r14-2026-12-05/`、`device-logs/smoke-r15-2026-12-05/`、`device-logs/final-v0140-r13/`、`device-logs/final-v0140-post-clean/`（均为三台 logcat + TEST xml）。
- `v0.14.0/138` 干净构建 `build-apk.ps1` 成功：`YinYue-v0.14.0.apk` 29,470,505 字节，SHA-256 `9EC89395D329F768D5C51BD45E0A3737661DEAC492E704A2EF678A3D4D9B0128`；`aapt2 dump badging` 确认 `versionCode=138 / versionName=0.14.0`。
- `v0.14.0/138` 解析窗口二次修复后的连续五轮真实网络冒烟（`smoke-r22` / `r23` / `r24` / `r25` / `r26`，clean 构建 + 三台安装同一 APK）**15/15 全绿**：
  - 三台每轮均 `1/1` 通过、0 失败；`B站兜底：开始` 均为 **0**；`Timed out waiting for 13000/20000` 均为 **0**。
  - r24 三台首曲均为脚本源（kw / kw / kw），`起播等待超时=0`、`慢连接宽限=0`；轨迹 `1→0 0→1 1→0`；尾部 `seek≈dur-2000` 后自然续播。
  - r25 / r26（交付 APK 同码复跑）三台同样全绿：首曲 kw / kw / kw 与 kw / kw / mg，`B站兜底=0`、解析超时=0；轨迹与尾部均正常。
  - r23 中 5554/5556 出现首曲 `buffering` 未出首包（冷启动 CDN 抖动），走「慢连接宽限 → 亚军接播」后成功，仍为脚本源、无 B 站兜底；r24 未复现；r25 中 5556 单次首包慢（`buffered=26`）在 1.9s 内自行起播。
  - 证据：`device-logs/smoke-r22-strict-v0140.txt`、`smoke-r23-strict-v0140.txt`、`smoke-r24-strict-v0140.txt`、`smoke-r25-strict-v0140.txt`、`smoke-r26-strict-v0140.txt`；`device-logs/build-strict-r22-v0140.txt`、`build-strict-r23-v0140.txt`。
- `v0.14.0/138` 同一 APK 三台常规仪器回归 `:app:connectedDebugAndroidTest`：每台 **42 执行 + 1 跳过**，**0 失败**（证据 `device-logs/connected-strict-r22.txt`）。
- `v0.13.95/135` 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL（app **398**、core-domain 94、core-script 32，合计 524，0 失败；2026-12-05 复跑确认）。
- `v0.13.95/135` 三台 AVD 常规仪器回归 `:app:connectedDebugAndroidTest`：每台 37 执行 + 1 跳过（真实网络冒烟 opt-in），**0 失败**（5554 / 5556 / 5558）。
- `v0.13.95/135` 三台 AVD 真实网络冒烟（`RealNetworkSmokeDeviceTest` + `yy.smoke.realNetwork=true`）全绿：
  - 起播：三台均脚本源直链（kw / kw / tx），`linksSummary` 均不含「B站」，无 `B站兜底：开始`。
  - 基准纠正：`候选基准被链接池纠正：249s → 269s / 268s（池 28/40 条，基准支持 4/5，主导支持 6/9）「晴天」`、
    `87s → 239s（池 53 条，基准支持 4，主导支持 14）「勇气」`。
  - 尾部：`尾部 seek=267792/269792` → 自然播完 → 自动续播并进入播放态。
  - 连切：`NEXT 三连 size=2 轨迹= 1→0 0→1 1→0（逐次校验已通过）`，并有 `旧起播请求已被取代，静默退出（seq=2 当前=3 id=44）` 实证守卫生效。
  - 证据日志：`device-logs/smoke-final-2026-12-05/`（三台 logcat + TEST-*.xml）。
- `v0.13.94/134` 三台 AVD（yinyue-smoke / smoke2 / smoke3）`:app:connectedDebugAndroidTest` 各 **36/36** 通过，0 失败（2026-12-05 复跑：`Starting 36 tests` ×3，`Finished 36 tests` ×3，`BUILD SUCCESSFUL in 3m 22s`）。
- `v0.13.94/134` 车机四类问题修复与验证（2026-12-05）：
  - 第 4 类「播放键变停止键」根因补齐：media3 1.4.1 在无当前媒体项时走
    `MediaSession.Callback.onPlaybackResumption`，默认实现抛
    `UnsupportedOperationException`，恢复链此前只挂在 `player.play()` 上，永远不可达。
    已实现该回调：队列已有内容直接复用，队列为空查 `play_record` 最近 50 首装配队列，
    由 `QueueAwarePlayer.play()` 的 blank 窗口分支进入应用侧起播链。
    三台 AVD 设备用例 `MediaKeyResumeDeviceTest` 由红转绿，日志
    `播放恢复：… → 应用侧播放链`，`UnsupportedOperationException` 消失。
  - 第 1 类「连续切歌」补两层硬约束：① 用户手势令牌（`userGestureToken`），
    用户点歌/切歌/恢复即递增，旧失败链在 autoSkip 前比对令牌不一致即静默退出
    （`lastStartEpoch` 会被自动跳歌链自身推进，无法识别用户接管）；
    ② 熔断闩锁（`autoSkipTripped`），连续自动跳歌到 5 首后置位，只有用户手势解除，
    修复「到上限清零 → 下一轮重新烧队列」的无限烧穿（真机冒烟 18:12 日志实锤）。
  - 第 3 类「剩 2s 停止」沿用实际时长优先的尾部死区基准（`tailDeadZoneBase`）+
    实际时长 95% 提前结束判定，`TailStallSkipTest` 覆盖。
  - 第 2 类「B 站兜底」是三个叠加根因（2026-12-05 三 AVD 真实网络实锤）：
    ① 竞速引擎结论用 `Channel<Resolved?>` 传递，失败结论 `trySend(null)` 被 Channel
    当作空元素丢弃——全部引擎都失败时收集端一条消息都收不到，只能等满超时；已改非空
    `EngineVerdict` 包装 + 显式终止条件（冠军 / 全部结论 / 通道关闭）。
    ② 在途解析被反复重启：1010 手机版 `musicUrl` 实测 4.3–8s，而快速竞速 1.6s、慢轮
    2.7s、引擎救场 1.6s 各自从头重启并取消，没有任何一轮能跑到结果 → 每轮 `winners=0/8`；
    已改为按 linkId 复用同一在途 `Deferred`（独立 `resolveScope`），竞速取消只停等待。
    ③ 超时被误判成死链：旧逻辑把脚本超时/取消也写 `EXPIRED`，5554 链接池 52→36→…→4，
    最后必然「候选 0 条 → 兜底」；现在只有 `explicitFailure` 才判失效。
    修复后三台 AVD 复测：竞速 0.9~1.1s、全部走脚本源（kw/wy/mg），无一次 B 站兜底；
    5558 中途一次兜底经审计为合规（`finished=8/8`，8 条候选全部真实出结论）。
- `v0.13.94/134` 真实媒体键冒烟（emulator-5558，`keyevent 126/87`）：
  - PLAY：`MediaKeyReceiver → 播放键恢复（3 首队列）→ playInternal`，
    无网络时按预期 `B站兜底失败 → 自动跳歌 → 第 5 首熔断停止`（10s 内不再继续烧）。
  - NEXT 三连：应用侧每键一条 `媒体键 NEXT → 会话 seekToNext → nextTrack（fromUser=true）`，
    不再出现一次按键两次跳转（媒体键双发已修）。
  - 说明：模拟器 `input keyevent` 的系统投递层偶发丢键（日志 `PendingIntentHolder`
    只发 1 次），应用侧计数与投递一致；真机车机协议仍需复测。
- `v0.13.94/134` 模拟器冷启动成功，进程存活；`keyevent 126` 真实媒体键命中 `播放键恢复 → 应用侧播放链 → playInternal`，停止态恢复链路已验证（无网络时按预期进入 B 站兜底并失败）。
- `v0.13.94/134` 本轮补齐的两处审计项（2026-12-05）：
  - 车机 `seekTo(windowIndex, positionMs)` 旧实现丢弃 `positionMs`（拖到 2:30 却从 0:00 重播）。
    新增 `PlaybackCoordinator.seekWithinQueueItem`：同一曲目（含 MV，且队列下标一致）走原地
    seek，换曲才重建起播链；`seekToDefaultPosition` 同口径。`CarSeekDecisionTest` 7 例 +
    设备用例 `CarSeekPositionDeviceTest` 钉住换曲/越界不得被误拦。
  - `PlaybackStartWaiter` 旧口径只看 `bufferedPositionMs > 0`，停止/播完后的残留缓冲会被
    判「起播成功」→ 放弃后续候选并停在停止态。现按播放器状态判定（IDLE/ENDED 一律不算），
    `PlaybackStartSucceededTest` 6 例覆盖。
  - MV 队列切歌 / 音轨续播 / 本地 MV 起播补传封面，车机与通知栏大图不再丢失。
- `v0.13.94/134` 真实网络冒烟（三台 AVD，真实 1010 音源 + 五平台真实搜索）：
  - 起播：三台均脚本源直链成功（kw / wy / mg），无 B 站兜底。
  - NEXT 三连：队列下标 0→1→2→3，每键净推进 1，无跳两首、无烧穿。
  - 暂停/恢复：`PAUSE playing=false state=READY` → `RESUME ok=true playing=true`，播放键不再变停止键。
  - 尾部：seek 到剩 2s（237333/239333）后自然播完 → 自动续播下一首并进入播放（
    `TAIL auto-advance playing=true`），未出现「下一首被停止」。
  - 本次复跑还覆盖：`OwnStartEpochTest`（自身起播纪元）、`PlaybackStartSucceededTest`（晚到就绪）、
    `FallbackGateExhaustionTest`（兜底准入）、`ScriptDownloadCandidatesTest`（镜像候选），
    以及设备用例 `RapidNextDeviceTest`、`MediaKeyResumeDeviceTest`、`CarSeekPositionDeviceTest`、
    `DurationOwnershipDeviceTest`，全部随三台 36/36 通过。
  - 冒烟用例 `RealNetworkSmokeDeviceTest` 已固化为 opt-in：默认跳过，仅 `yy.smoke.realNetwork=true` 时执行。
- 仍待真机/车机验证：真实车机媒体键协议（模拟器 `input keyevent` 投递层偶发丢键）、
  车机整队列表与进度同步、外放、断网兜底、B 站兜底真实网络路径。
- 起播耗时仍有 5~12s 的尾部（脚本单链 8s 超时 + 播放器首包 2~3s，如 5558 实测
  `resolve tx: success 8331ms` → 起播 12.5s）。这不是编排空转，属外部源慢；
  已通过「在途复用 + 首条可播即接播 + 晚到结果缓存」把重复等待消掉，
  后续若要再压时延，需要给脚本侧更快的链路（源本身），或起播首包预连接。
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

## 2026-12-20 收口（v0.14.3 ~ v0.14.17）

本轮围绕「打开 App 第一首放别的歌 / 显示 A 声音 B / 真实网络反复切歌超时 / 错版本」完成：

12. **真机日志错版本流仍出声导致歌词/声音不符（v0.14.17）**：真机日志 20:39:54《落日微醺》两条 kw 流时长 254s/231s vs 基准 238s 被时长校验剔除后，旧逻辑只收口 switching 不静音，慢轮/收尾 0 可播后抖动重试又因错流仍 isPlaying 被判定“本曲已起播”跳过，最终用户听到错版本而歌词按当前歌加载。修复：`verifyStreamDuration`/晚到补校验确认错版本时立即 `PlayerController.pauseKeepItem()` 静音（`pauseKeepItem` 改为缓冲中亦执行 `c.pause()`）；抖动重试通过 `jitterEffectiveProgress` 将被拒流视为未起播且位置归零，继续换源；终态若仅剩被拒流则 `stopAndClear()` 不留错版本项；全部候选失败不再把错版本流当“已起播”。新增 `PlaybackOrchestrationDecisionTest` 2 例。
13. **被剔除的错版本流仍被当成「已收口在线」（v0.14.18）**：时长校验剔除后播放器可能仍在出声，`nowPlaying` 却保留 `linksSummary=脚本源` + `switching=false` + `isPlaying=true`，UI 与真实网络冒烟 `awaitStarted` 都会把这条错版本当成正常起播（2026-12-19 待观察项）。修复：新增纯函数 `PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(liveUrl, rejectedUrl, linksSummary)`，`PlaybackCoordinator` 在「起播时长校验剔除」与「晚到补校验剔除」两处统一调用 `markDurationRejectedLive(url)` —— 当前流确实是被剔除 URL 且摘要不是 B 站时，清空 `linksSummary`、收口 `switching`、写 `linkState=时长不符`，等换源成功再由 `settleAudioStreamSuccess` 覆写；`RealNetworkSmokeDeviceTest.awaitStarted` 同步加 `!MusicUrlResolver.isUrlRejected(liveUrl)` 门禁并输出 `rejected=` 便于对账。`RejectedUrlGuardTest` 新增 3 例。
3. **定时器泵启动顺序（v0.14.5）**：`LxScriptEngine.load()` 在等待 inited 前启动 `startTimerPump`，修复依赖 `setTimeout` 发 inited 的脚本（统一音乐源）10s 超时；`LxScriptEngineTest` 新增用例。
4. **probe-aware 多脚本竞速与严格探测（v0.14.6~.8）**：`MusicUrlResolver.Resolved.probed`、`EngineVerdict.fallback`；脚本返回 URL 后先首包探测，probed 才写锁/combo；`SourceResolution.awaitFirstPlayable` 只认 `probed/ok`；`prewarm` 6s→8.5s（后 8.5s）且只认 probed；`resolveOnce` 命中新鲜锁返回 `probed=true`（不重复探测）。
5. **预热选链与起播同口径（v0.14.12）**：`DurationGuardPolicy.preflightBaseline` + `SourcePreflight.warmOne` 传入与 `PlaybackCoordinator.prepareCands` 相同的 `baselineDurationMs`（池主导时长佐证），避免预热锁定 364s 错版本、起播又被 ±5s 窗口踢掉导致锁失效。
6. **时长拒收从 link 级升级为 URL 级（v0.14.13）**：`MusicUrlResolver.rejectUrl/isUrlRejected`（按 scheme+host+path 记拒，忽略 vkey 等每次变化的签名参数）；`verifyStreamDuration`/晚到补校验只拒坏 URL 并清锁，不封死整条 link，另一脚本仍可返回完整版。
7. **试听片段在探测层拦截（v0.14.15）**：`fetchProbe` 读取 `Content-Range/Content-Length` 总字节数，按标称码率（128k/320k）估算：总大小 < 目标时长对应字节的 30% → `PROBE_WRONG_DURATION`，引擎直接丢弃且不降级 fallback，预热不写锁（修复 1010 tx 返回 60s 试听被锁定后首播 2s 踢掉、重播重新解析/B站兜底）。
8. **在途解析共享探测与清理（v0.14.14~.15）**：`probeAlive` 按 URL 共享在途/短期结果（两次窗口 SOP，总上限 2×1100ms，慢网首包超时后外层可等回同一个结果）；`probeClient` connect/read/call = 1200/1500/2000ms；新 play 请求取消其它歌曲在途解析，起播成功取消本歌剩余候选解析，防止引擎被旧候选淹没。
9. **`verifyStreamDuration` 轮询 bug（v0.14.14）**：`repeat(10){ ... if (dur>1s) return@repeat }` 中 `return@repeat` 只是 continue，导致每次起播固定白等 1.5s；改为 `while` 就绪即停（实测流时长等待 1.5s → 150~400ms）。
10. **快速三连 NEXT 迟到旧链拉回队列下标（v0.14.14）**：`playInternal` 的 stale 检查 + 取消旧解析 + 写 `currentMusicId` + `syncIndexToAudio` 与 `launchPlay` 的 `seq++` 纳入同一 `playRequestLock` 临界区，修复旧链越过检查后把队列下标从 5 拉回 4 导致三连少消费一次。
11. **真机日志 `YY-DL failed ... not an mp4 fragment (bad magic)`（v0.14.16）**：ISO BMFF box 布局是 `[4字节 size][4字节 type]`，旧实现读取前 4 字节与 `ftyp/styp` 比较（实际读到了 size 字段），导致合法 B 站 m4s 全被判坏文件；改为读 12 字节并校验 offset=4 的 box type、失败日志带 head hex；`MvSourceStore.validM4s` 统一复用 `VideoStore.isValidM4sFile`，消除双份口径漂移；`VideoStoreM4sMagicTest` 改为真实 box 头测试。
12. **真机日志错版本流仍出声导致歌词/声音不符（v0.14.17）**：真机日志 20:39:54《落日微醺》两条 kw 流时长 254s/231s vs 基准 238s 被时长校验剔除后，旧逻辑只收口 switching 不静音，慢轮/收尾 0 可播后抖动重试又因错流仍 isPlaying 被判定“本曲已起播”跳过，最终用户听到错版本而歌词按当前歌加载。修复：`verifyStreamDuration`/晚到补校验确认错版本时立即 `PlayerController.pauseKeepItem()` 静音（`pauseKeepItem` 改为缓冲中亦执行 `c.pause()`）；抖动重试通过 `jitterEffectiveProgress` 将被拒流视为未起播且位置归零，继续换源；终态若仅剩被拒流则 `stopAndClear()` 不留错版本项；全部候选失败不再把错版本流当“已起播”。新增 `PlaybackOrchestrationDecisionTest` 2 例。
13. **被剔除的错版本流仍被当成「已收口在线」（v0.14.18）**：时长校验剔除后播放器可能仍在出声，`nowPlaying` 却保留 `linksSummary=脚本源` + `switching=false` + `isPlaying=true`，UI 与真实网络冒烟 `awaitStarted` 都会把这条错版本当成正常起播（2026-12-19 待观察项）。修复：新增纯函数 `PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(liveUrl, rejectedUrl, linksSummary)`，`PlaybackCoordinator` 在「起播时长校验剔除」与「晚到补校验剔除」两处统一调用 `markDurationRejectedLive(url)` —— 当前流确实是被剔除 URL 且摘要不是 B 站时，清空 `linksSummary`、收口 `switching`、写 `linkState=时长不符`，等换源成功再由 `settleAudioStreamSuccess` 覆写；`RealNetworkSmokeDeviceTest.awaitStarted` 同步加 `!MusicUrlResolver.isUrlRejected(liveUrl)` 门禁并输出 `rejected=` 便于对账。`RejectedUrlGuardTest` 新增 3 例。

## 2026-12-20 二轮收口（v0.14.19）：5s 静音拆解 → 运行期时长共识 + 慢轮提前预热

真机日志 `log/runtime_log.txt`（20:07~22:10）定位到两条确定根因，本轮按最小改动收口：

14. **运行期时长共识纠正基准（《相见恨晚》查找表污染，v0.14.19）**：22:09:04 同一秒内 wy 与 kw
    两条**独立平台**流都报 254s，而查找表/实体持久值只有 232s（单一来源被错版本污染）→ 旧口径把
    两条真实流全剔除，最后放行 229s 的错版本（恰好落在 232±5s 内），用户听感与歌词不符。
    修复：`DurationGuardPolicy.runtimeConsensusBaseline(samples, currentBaseline)` —— 至少 2 个
    **不同平台**的实测流时长跨度 ≤`CONSENSUS_SAME_VERSION_MS(2s)`、代表值与当前基准差
    >`CONSENSUS_MIN_BASELINE_GAP_MS(5s)` 且值合理（60s~15min）才采纳；`PlaybackCoordinator`
    在 `verifyStreamDuration` 里按歌累积实测值（`observedDurationsBySong`），共识成立即
    `StandardDurationResolver.adoptRuntimeConsensus()` 写会话表 + 实体表（`music.durationMs`）
    并**直接放行当前流**（不再 pause/重播），同时把本地 `baselineDuration` 更新为新值；
    日志锚点 `运行期时长共识纠正基准：232s → 254s（实测 wy=254s, kw=254s）`。
    反向保护保留：《起风了》257s 基准不会被单平台 kw 的 312s/325s/179s 拉走（单平台不算印证）。
    `DurationConsensusTest` 新增 10 例（含 232→254 实锤、同平台不算、5s 内不纠正、跨度 >2s 不合并、
    35s 试听不参与、单平台错版本不拉走基准）。
15. **慢轮提前预热（5s 静音里的 2.4s 串行段，v0.14.19）**：旧编排「快速竞速失败 → 才启动慢轮」
    两段串行。《起风了》22:09:33 那轮：竞速 1.1s（冠军 kg 65s 被剔除）→ 亚军 kw 312s/325s 再剔除
    （各 ~1s）→ 慢轮 2.4s → 起播校验 0.3s = 5.2s，其中慢轮 2.4s 是纯白等。修复：
    `SourceResolution.prewarmSlowRound(context, musicId, links, music)` 在**竞速开始时**就把
    剩余候选并行丢进后台解析（`RaceDispatch.resolveWork` 独立 4 线程池，不占 orchestration
    2 线程、不占共享 IO；`resolver.resolve` 按 linkId 在途去重，竞速侧同链请求直接 join），
    慢轮真正需要时直接复用结果；起播成功 `settleAudioStreamSuccess` 调
    `cancelWarmForMusic(musicId)`、新起播请求调 `cancelWarmExceptMusic(musicId)` 取消残留预热。
    日志锚点 `慢轮接入提前预热：剩余 N 条候选解析已在途，直接复用结果`。

### v0.14.19 验证

- 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：
  **608 例**（app 480、core-domain 94、core-script 34），0 失败 / 0 跳过。
- 连续 3 轮全量回归（每轮：全量单测 + emulator-5554 全量 46 项 instrumentation，同时开启
  `yy.smoke.realNetwork=true` 与 `yy.stress.realNetwork=true`）全部通过：
  轮 1 单测 20.3s / 设备 215.3s `OK (46 tests)`；轮 2 2.3s / 223.0s `OK (46 tests)`；
  轮 3 2.3s / 214.6s `OK (46 tests)`。
- 三轮日志指标：`Timed out waiting=0`、`YY-SKIP=0`、`FATAL EXCEPTION=0`；冒烟首曲
  `kw@128k` 起播 2.4s、`尾部 seek=267792/269792` 后自动续播、轨迹 `1→0 0→1 1→0`；
  常规起播 1.7–3.3s（kw/tx@128k）。
- 产物：`YinYue-v0.14.19.apk` 29,503,277 字节，SHA-256
  `B52B63AA96FFE851BEC12998091095C5261A63D67A325E087CF227455488B5C5`。

### 2026-12-20 三轮收口（v0.14.20）：真机实测暴露的两处回归

真机日志 `log/runtime_log (2).txt`（23:37–23:40，v0.14.19）确认上一轮两项逻辑**首次在真机生效**：
`运行期时长共识纠正基准：232s → 254s（实测 kw=254s, wy=254s）「相见恨晚」→ 当前流放行`（下一轮同曲
1.2s 直接通过）、`慢轮接入提前预热` 4 次。同时暴露两处必须修的回归：

16. **时长剔除分支丢了三条记账（v0.14.19 回归，v0.14.20 修）**：日志实锤「已剔平台={}」恒空
    （旧版是 `{kg=1, kw=1}`）、《起风了》23:39:26 与 23:40:21 两轮踢掉的是**同一批**坏链
    （kw 312s / 325s / kg 65s / kw 12s）、《山水之间》kw 连踢 213s/229s 后仍排第一。根因是
    v0.14.13「URL 级拒收」改造时 `verifyStreamDuration` 剔除分支漏掉三行：`MusicUrlResolver.rejectUrl`
    （URL 级拒收 TTL 30min，否则 comboCache/锁里的坏链下轮又被复用）、`platformRejectsBySong[platform]++`
    （同平台坏池降级）、`hadDurationReject = true`（连切「有剔除就保留慢轮」恒 false）。三行已补回；
    `DurationRejectAccountingTest` 2 例用源码断言钉住三条记账都在剔除分支里。
17. **预热命中后慢轮仍等满全量（v0.14.20 修）**：日志 23:39:18 打印「慢轮接入提前预热：剩余 10 条
    候选解析已在途」，23:39:21.558 慢轮#1 仍等满 **3420ms** 才拿到 4 条可播、起播 4876ms——预热
    一分没省。根因是 `resolveAllPlayable` 的 `maxResults = Int.MAX_VALUE` 语义为「等全部候选落定
    或预算耗尽」。新增 `SourceResolution.slowRaceFirstPlayable`（`resolveRankedPlayable` +
    `maxResults=1` + `postWinnerGraceMs=0`，与在途收尾 `awaitFirstPlayable` 同口径），慢轮第 1 轮
    在预热命中时改用「首条可播立即接播」；未预热时保持旧全量语义。日志新增后缀
    `，预热命中·首条可播即接播`。

### v0.14.20 验证

- 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：
  **610 例**（app 482、core-domain 94、core-script 34），0 失败 / 0 跳过。
- 连续 3 轮全量回归（每轮：全量单测 + emulator-5554 全量 46 项 instrumentation，同时开启
  `yy.smoke.realNetwork=true` 与 `yy.stress.realNetwork=true`）全部通过：
  轮 1 单测 23.7s / 设备 200.1s `OK (46 tests)`；轮 2 2.3s / 168.8s `OK (46 tests)`；
  轮 3 2.0s / 167.7s `OK (46 tests)`。三轮 `Timed out waiting=0` / `YY-SKIP=0` /
  `FATAL EXCEPTION=0`。
- 产物：`YinYue-v0.14.20.apk` 29,519,661 字节，SHA-256
  `27CDC17FD64005A230628B45D66B05930C6787AE0EBDDE4E37F2C8001D85318A`。


### 2026-12-21 四轮收口（v0.14.21 ~ v0.14.22）：真机日志《Lemon》/《起风了》问题

真机日志 `log/runtime_log (3).txt`（00:00:32 起，v0.14.20）先确认上轮修复全部生效：
`已剔平台={kg=1}` / `{kw=1}` 不再恒空、`慢轮#1 检测 2ms → 1 条可播（…，预热命中·首条可播即接播）`
（旧 3420ms → 2ms）、《相见恨晚》共识纠正后下一轮 1.2s 直通。同时暴露三个新问题：

18. **竞速冠军不看原唱/优先级（《Lemon》三次三条不同链接，v0.14.21）**：真机 00:00:56 /
    00:01:02 / 00:01:09 三次播放《Lemon》命中三条不同链接（kw flac / kw ogg / wy），
    第一次女声、第二次原唱——旧口径「谁先解析完谁当冠军」不看 `originTag`
    （原唱=1 / 翻唱=0 / 未知=-1）与 `priorityScore`。修复：`CandidateBootPolicy.pickRaceChampion`
    在**已经解析完的**结果里优先挑原唱（同层内保留竞速就绪序，速度不变、不多等一秒），
    全部非原唱时退回就绪序；平台剔除降级（根因⑪）语义保持不变。
    `RaceChampionPriorityTest` 5 例（含 Lemon 真机形态、同分保持就绪序、全非原唱不空等）。
19. **慢轮首条可播不看平台剔除计数（《起风了》kw 312s→325s→311s 三连踢，v0.14.21）**：
    预热模式下慢轮每轮取「首条可播」，但没做平台降级——已剔 ≥2 的 kw 整池仍连续三次被选中。
    修复：预热模式的慢轮先在**未降级平台**里取首条可播，全被降级时才回退全量
    （与 `pickNextRunnerUp` 的 `<2` 语义对齐）。
20. **预热模式慢轮轮次上限仍是 3（v0.14.22）**：预热模式每轮只试 1 条（试过即记入 tried），
    旧上限 3 轮在《起风了》现场是临界（先剔 kw 311s + kg 65s 才拿到 257s）。新增
    `CandidateBootPolicy.slowRoundLimit(warmMode)`：预热模式 8 轮、非预热维持旧口径 3 轮。
    `SlowRoundCapTest` 3 例钉住。
21. **冠军降级日志自相矛盾（v0.14.22）**：真机日志出现
    `毒池冠军降级：跳过已剔平台 tx（剔次=null）→ tx`（同平台、剔次为空）——因为原唱优先换选
    也走了「毒池降级」文案。现在两种原因分开记：被剔 ≥2 记 `毒池冠军降级`，
    否则记 `原唱优先换冠军：A(origin=x score=y) → B(origin=x score=y)`。

### v0.14.21 ~ v0.14.22 验证

- 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：
  **618 例**（app 490、core-domain 94、core-script 34），0 失败 / 0 跳过
  （新增 `RaceChampionPriorityTest` 5 例 + `SlowRoundCapTest` 3 例）。
- `v0.14.21/159` 三轮全量回归：轮 1/2 通过，轮 3 失败 1 项
  （`MultiSourceStressDeviceTest` 自然续播 5036ms > 5000ms，超 36ms，见版本头记录 →
  单独复跑通过，判为外部网络抖动）。
- `v0.14.22/160` 三轮全量回归**全部通过**（每轮 46 tests）：
  轮 1 单测 2.4s / 设备 142.1s；轮 2 2.4s / 133.7s；轮 3 2.2s / 131.4s。
  三轮 `Timed out waiting=0` / `YY-SKIP=0` / `FATAL EXCEPTION=0`。
- 产物：`YinYue-v0.14.22.apk` 29,830,690 字节（multidex 21→22，无多余 assets），
  SHA-256 `1753AA3699A77B60CC4A09F94EA3D31542664115F0E5236B39056C0F1761D892`。

### 2026-12-21 五轮收口（v0.14.23 ~ v0.14.25）：真机日志《九张机》《相见恨晚》停滞熔断

真机日志 `log/runtime_log.txt`（07:45 会话 pid 18529，v0.14.22）确认上轮三项修复生效：
`运行期时长共识纠正基准：232s → 254s（kw=254s, kw=246s, wy=254s）`、`慢轮#1 检测 2ms`（预热命中）、
`毒池冠军降级：跳过已剔平台 kw（剔次=2）→ wy`。同时暴露一个严重问题：

22. **切歌后 focus loss 被误判成「起播成功」（《九张机》07:54:11、相见恨晚 08:06:09，v0.14.23）**：
    日志链 `YY-FOCUS 切歌后 20ms 的 focus loss，自动恢复播放` → `player state=READY buffered=1959`
    → `起播 909ms` → **15s 后 `播放停滞（15s 无推进 @0s）断点重竞速` → 复发 → 熔断暂停**。
    根因：`playbackStartSucceeded` 的 `READY + durationMs>0` 分支不看播放意图 `playWhenReady`——
    被 focus loss 暂停（playWhenReady=false）的流被当成「起播成功」→ 链路收口 switching=false →
    看门狗只在 switching=true 时接管 → 15s 后才判停滞。修复：`playbackStartSucceeded` 新增
    `playWhenReady` 参数（默认 true 保持旧口径），`PlaybackStartWaiter.wait` 传入
    `state.playWhenReady`；`!playWhenReady` 直接返回 false。`PlaybackStartSucceededTest` 新增 4 例。
    同轮补上诊断缺口：`YY-CAR` 加入 `RuntimeLogCollector.TAGS`（之前车机/占位过渡日志未采集）；
    停滞日志补 `isPlaying/playWhenReady/state/dur/buffered/url` 字段。
23. **三连 NEXT 被旧链拉回下标（2026-12-21 设备实锤：期望 idx=5 实际=2，v0.14.24）**：
    日志 `队列下标对齐 5 → 4（musicId=2）`——`nextTrack`/`previousTrack` 的 `fromUser=true`
    分支把 `playQueueItem(item)` 放在 `synchronized(playRequestLock)` 之外调用，NEXT#1 的
    `playQueueItem` 被主线程延迟到三连都跳完后才执行 → `play(2)` 拿到最新 seq（不 stale）→
    `syncIndexToAudio(2)` 把下标从 5 拉回 4。修复：`fromUser=true` 的 `playQueueItem` 也移入
    同一临界区（`launchPlay` 本身就在这把锁里，reentrant 安全）。
24. **慢轮等待期间本链流已就绪仍白等（顺序切歌#2 6573ms，v0.14.25）**：
    日志：`07:51:44.490` 竞速冠军 kw → `07:51:47.024` 起播等待超时（2.5s）→ 慢连接宽限 1022ms
    → `07:51:48.058` 慢轮 2000ms → `07:51:50.065` 慢轮 0 条可播 → `跳过B站兜底：当前脚本源已在播
    （dur=223503ms）` → SETTLE 6573ms。根因：冠军流在慢轮等待的 2 秒里才 READY，但慢轮期间
    从不检查 `launchedStreamSettled`。修复：`SourceResolution.slowRaceFirstPlayable` 新增
    `abortIfSettled` 回调（200ms 轮询），慢轮期间本链流就绪立即收手；慢轮返回空且流已就绪时
    直接收口返回（不再白走兜底门禁）。

### v0.14.23 ~ v0.14.25 验证

- 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：
  **622 例**（app 494、core-domain 94、core-script 34），0 失败 / 0 跳过
  （新增 `PlaybackStartSucceededTest` 4 例）。
- `v0.14.23/161` 三轮回归：因**模拟器冷启动后网络不可达**（`ping 8.8.8.8` → `Network is unreachable`，
  eth0/wlan0 DOWN）三轮均失败（每轮 2 项：预热 0 源 + 首曲 30s 未起播），非代码回归；
  手动 `adb root` + `cmd wifi connect-network AndroidWifi open` 后网络恢复。
- `v0.14.24/162` 三轮回归：轮 1/3 通过，轮 2 失败 1 项（`MultiSourceStressDeviceTest`
  顺序切歌#2 6573ms > 5000ms，见第 24 条）。
- `v0.14.25/163` 三轮全量回归**全部通过**（每轮 46 tests）：
  轮 1 单测 22.7s / 设备 179.5s；轮 2 2.3s / 175.7s；轮 3 2.2s / 180.8s。
  三轮 `Timed out waiting=0` / `YY-SKIP=0` / `FATAL EXCEPTION=0` / `播放停滞=0`。
- 产物：`YinYue-v0.14.25.apk` 29,519,661 字节，SHA-256
  `d3cd951773d7b0e499dc36f67a277bf4c2e1df190138aee7891db2b4ececf296`。

### 2026-12-21 用户报告两项收口（v0.14.26）

25. **《相见恨晚》两次播放音源不同、第一次不是原唱（v0.14.26）**：
    20:38 真机会话复现：首次竞速冠军 kw 254s（原唱时长）被错误的 232s 查找表基准
    剔除（差 22s）→ 慢轮#1「预热命中·首条可播即接播」不看 `originTag`，把 kw 229s
    非原唱短版（恰落 232±5s 内）直接接上；直到第二次（kw 已剔 2 次降级）才接播 wy
    原唱。08:06 会话又因「运行期共识 232s→254s」晚到才放行 wy 254s。修复：预热慢轮
    原唱优先——`CandidateBootPolicy.originalTierPool(pool)`（`originTag>0`）+ 有界宽限
    `ORIGINAL_TIER_WAIT_MS=600ms`，先只在原唱层取首条可播，拿不到再回退全量池
    （日志 `慢轮原唱层命中` / `慢轮原唱层无结果 → 回退全量池`），不新增恢复路径。
26. **点「下一首」后界面仍显示上一首、过一会儿才切过去（v0.14.26）**：
    `playInternal` 的 `_nowPlaying` 更新排在 `findById → 基准计算 → 停播放器` 之后，
    且 `lyricText` 从不清空（`LyricsLoader.beginTrack` 加载新歌词要逐平台网络请求，
    期间整屏挂着上一首歌词）。修复：①新增 `PendingNowPlayingPolicy.pendingTrack`——
    `playQueueItem`/`playQueueItemAt` 切歌瞬间立即把曲名/歌手切到目标曲，清 `lyricText`/
    `linksSummary`/`durationMs`/`coverUrl`/`linkState`/`mvMode`/`mvAudioUrl`/`playingLinkId`，
    `switching=true`；②`playInternal` 把 `_nowPlaying` 更新提前到 `findById` 之后立即落盘
    并清 `lyricText=null`；③`LyricsLoader.beginTrack` 开头立即 `onLyric(null)`。
    新增单测 `PendingNowPlayingPolicyTest`(3) + `WarmSlowOriginalPriorityTest`(4)。

### v0.14.26 验证

- 全量单测 `:app:testDebugUnitTest :core-domain:test :core-script:test` BUILD SUCCESSFUL：
  **629 例**（app 501、core-domain 94、core-script 34），0 失败 / 0 跳过。
- `v0.14.26/164` 连续 3 轮全量回归（full164b）**全部通过**（每轮 46 tests）：
  轮 1 单测 3.0s / 设备 203.9s；轮 2 2.6s / 164.2s；轮 3 3.1s / 160.5s；
  三轮 `Timed out waiting=0` / `YY-SKIP=0` / `FATAL EXCEPTION=0` / `播放停滞=0`。
  （full164 首轮轮 1 失败 1 项为系统媒体键 `STOP` 外部事件，轮 1 单独复跑通过。）
- 产物：`YinYue-v0.14.26.apk` 29,519,657 字节，SHA-256
  `ee85e5dee5d71c7c56404a09a43c73a32a7b40afbc8014f91154658e8b6ef707`。

## 待观察

### 2026-12-21 测试方案重写与 10+10 扩容（v0.14.27）

用户真机一测就出问题、模拟器回归测不出来，要求扩容到 10 歌 + 全脚本 + 全 5 平台、
重写设备用例并补真机场景。先查实根因：模拟器 DB 106 首歌 **0 条 wy 链接**。

27. **网易云搜索 eapi 被限频 405 → 网页版 cloudsearch 回退（v0.14.27）**：实测 eapi/batch
    返回 `{"code":405,"message":"操作频繁，请稍候再试"}`，导致 wy 平台链接永远不会落库
    （压力队列只有 kg/kw/mg/tx，缺 wy）。`WyProvider.search` 改为 eapi 失败/空结果时回退
    `https://music.163.com/api/cloudsearch/pc`（复用 `parseTracks` 的 ar/al/dt 字段）；
    新增 `WyWebSearchFallbackParseTest` 2 例。
28. **压力场景扩容为 10 首五平台歌曲 + 全部 8 个脚本资产（v0.14.27）**：
    - 脚本：导入全部 8 个资产（新增 ciallo / huaiban_beta5 / xinghai-2.3.0），按导入 id 启用；
      注：`huaiban_beta5.js` 自检误拉到新版本 v1.3.0 后自锁不初始化 → 实际生效 7 个引擎
      （日志 `禁用未就绪音源 花瓣源…`，断言≥ 7）。
    - 种子：清 `search_cache` 后按非周杰伦热门曲搜索（周杰伦 wy 搜索只返翻唱，不选），凑够
      ≥12 首**每首都覆盖 kg/kw/mg/tx/wy** 的候选；再清锁预热选出 10 首，断言每首五平台、
      队列固定 10 首（注：首轮实测种子搜索 19.2s、预热 23.5s；全绿后持久库已有候选，后续轮更快）。
    - 新增场景 J（切歌瞬间界面）：`nextTrack` 返回后立即断言 `nowPlaying.musicId/songName`
      已切到目标曲、`switching=true`、`lyricText=null`、`linksSummary=""`；再等收口。
    - 新增场景 K（切歌后 3s 内焦点被夺）：测试主动 `requestAudioFocus(AUDIOFOCUS_GAIN)` 抢焦点，
      断言 `pausedByLoss=true`（真实触发 `AUDIO_FOCUS_LOSS` → playWhenReady=false），释放后
      15s 内自动恢复到 isPlaying=true 且 `switching=false`、`exhausted=false`。
29. **新增设备用例 `RealDeviceScenarioDeviceTest`（2 例，设备用例 46→48）**：
    ① 运行期共识：232s 错误基准 + kw/wy 实测 254s → `DurationGuardPolicy.runtimeConsensusBaseline`
       返回 254s → `StandardDurationResolver.adoptRuntimeConsensus` 同步写会话表与实体表，
       `instantBaseline` 立即返回 254s；
    ② 慢轮原唱层：翻唱（originTag=0、priorityScore=999）排前时，`originalTierPool` 只留
       原唱（originTag=1），`SourceResolution.slowRaceFirstPlayable` 必须命中原唱锁链接。

### v0.14.27 验证

- 全量单测：**631 例**（app 503、core-domain 94、core-script 34），0 失败 / 0 跳过。
- `v0.14.27/165` 连续 3 轮全量回归：轮 1 单测 3.1s / 设备 125.8s `OK (48 tests)`；
  轮 2 3.2s / 131.1s `OK (48 tests)`；轮 3 2.8s / 125.4s `OK (48 tests)`；
  三轮指标 `Timed out waiting=0` / `YY-SKIP=0` / `FATAL EXCEPTION=0` / `播放停滞=0`；
  每轮压力场景：`压力队列 10 首` 均为 `[kg,kw,mg,tx,wy]`、`INSTANT_UI … lyricNull=true`、
  `FOCUS_LOSS grant=1 pausedByLoss=true` → 自动恢复、`STRESS_DONE ok songs=10 scripts=7`。
- 证据：`full165-3rounds-status.txt`、`full165-round{1,2,3}-{unit,console}.txt`、
  `device-logs/full165-round{1,2,3}-5554.logcat.txt`；单测类另见 `stress164_try2.txt`。
- 产物：`YinYue-v0.14.27.apk` 29,519,661 字节，SHA-256
  `ecbfbb2e9e9a5b44acc244aa7c24dacf51d6c07c01e01e2b49701db1aa2cf277`。

### 2026-12-21 真机日志对账（runtime_log (2) / runtime_live (2)，v0.14.27）：《九张机》首播 7.5s

pid 1858 会话（22:07:37 启动，已带 v0.14.27 新日志）确认新机制生效：
`标准时长查找表命中：九张机（244s）@wy`（wy 网页搜索回退）、`校验基准更新（校准晚到生效）：220s → 244s`、
`原唱优先换冠军：tx(origin=1 score=131) → wy(origin=1 score=141)`、
`毒池冠军降级：跳过已剔平台 kw（剔次=4）→ wy`。

暴露问题：**首次切到《九张机》耗时 7.5s**（22:08:05.549 nextTrack → 22:08:13.043 起播）：
- 竞速阶段 kw 池 4 条错版本流 220s/155s/205s/230s 连续被 244s 基准剔除（06.064/06.475/06.985/10.429）；
- 慢轮#1（预热命中）跑 3219ms 到全局预算耗尽仍 0 条可播（tx 5.7s / wy 6.7s 的脚本解析还在途）；
- **在途收尾 6ms 只取 first 一条（kw 230s）→ 剔除后直接退出收尾块** → 慢轮轮次=1 <2 被兜底门禁拦截
  → `全部候选失败，疑似瞬时抖动：2s 后自动重试` → 2s 后（12.446）重试竞速 52ms 命中 tx→原唱优先 wy
  → 13.043 起播 wy 244s；实际 tx/wy 在 11.2/12.3 就解析完了，白等了一整个 2s 抖动重试。

30. **在途收尾循环等待下一条可播（v0.14.28/166）**：把在途收尾从「`awaitFirstPlayable` 取 first 一次 +
    `playResolved` 一次」改为有界循环（≤`INFLIGHT_SETTLE_MS`）：只要还有未试候选在途、或仍有未被拒收的
    combo/锁缓存 URL（`CandidateBootPolicy.inflightCandidatePending`），就继续取下一条可播；失败的链记
    tried / 清锁后继续；新增日志 `在途收尾尝试 X 未成，继续等待下一条可播`。不改任何预算/门禁/恢复路径。

### v0.14.28 验证

- 全量单测：**635 例**（app 507、core-domain 94、core-script 34），0 失败 / 0 跳过
  （新增 `InflightSettleLoopTest` 4 例）。
- `v0.14.28/166` 连续 3 轮全量回归全部通过（每轮 48 tests）：轮 1 单测 21.8s / 设备 115.2s；
  轮 2 2.7s / 123.6s；轮 3 2.7s / 127.6s；三轮 `Timed out waiting=0` / `YY-SKIP=0` /
  `FATAL EXCEPTION=0` / `播放停滞=0`。
- 证据：`full166-3rounds-status.txt`、`full166-round{1,2,3}-{unit,console}.txt`、
  `device-logs/full166-round{1,2,3}-5554.logcat.txt`。
- 产物：`YinYue-v0.14.28.apk` 29,536,041 字节，SHA-256
  `7eb8d63ee1fd9bdc47ca8e7a86f61376cc585c8aa64a97976bc1782eeadf659f`。

### 2026-12-21 真机日志对账（runtime_log (3) / runtime_live (3)，v0.14.28）：《九张机》基准校准晚到竞态

pid 23911 会话（22:23:30 启动）两轮《九张机》：

- **22:23:45 首切（连切 rapid）**：`原唱优先换冠军：tx(origin=1 score=131) → wy(origin=1 score=141)`（wy 实测 244s 原唱）
  → 但缓存基准还是旧的 **220s** → 22:23:45.944 `时长偏差 stream=244s vs 查找表=220s（差 24s）@wy 剔除`
  （wy 正确版本被误剔，记 platformRejects[wy]=1 + URL 拒收）→ 22:23:46.061 才 `标准时长查找表命中：九张机（244s）@wy`
  → 46.251 `校验基准更新：220s → 244s` → 46.255 `起播 594ms（脚本 tx@flac24bit）`。
  即 **117ms 的校准晚到竞态**：正确 wy 被旧基准误拔，还污染了 wy 平台计数。
- **22:24:13 再回《九张机》**：`已剔平台={wy=1, kw=1}` → kw 坏池 220s/205s/155s 又白烧 3 条（205/155 剔除），
  再 `慢轮#1 检测 201ms → 1 条可播`（race#13 winner=tx）→ READY 14.828；
  注：14.8~29.8 两份导出日志缺 `起播`/`慢速补试成功` 两行（logcat 环形缓冲丢行，15s 后
  `后台预热开始：3 首（大鱼/Lemon/相见恨晚）` 即 warmNext 的 15s delay 证明 settle 在 ~14.87 完成）。

### 2026-12-22 收口（v0.14.29/167）

31. **剔除前等待在途官网校准并重判（校准基准晚到竞态）**：
    - `StandardDurationResolver` 新增 `inFlightCalibrations`（跟踪 `calibrateInBackground` 的在途 Deferred）与
      `awaitCalibrationIfInFlight(timeoutMs)`。
    - `PlaybackCoordinator.verifyStreamDuration` 在 `durationOffWithin` 成立、准备剔除前，若有在途官方校准则
      有界等待 `CALIBRATION_WAIT_BEFORE_REJECT_MS=1200ms`，重读会话表并以同一 `corroboratedBaseline` 口径重算基准；
    - 新增纯函数 `DurationGuardPolicy.lateBaselineRescuesStream(streamDur, staleBaseline, freshBaseline)`：
      新基准有效、不同于旧基准且流对新基准 ±5s 内合格 → 直接放行（不记 platformRejects / 不 rejectUrl / 不清锁），
      日志 `校准晚到重判：stream=244s 对旧基准=220s 超差，新基准=244s 合格 → 放行「九张机」@wy`。
    - 新增 `LateBaselineRescueTest` 5 例。不改任何恢复/兜底/预算路径。

### v0.14.29 验证

- 全量单测：**640 例**（app 512、core-domain 94、core-script 34），0 失败 / 0 跳过
  （新增 `LateBaselineRescueTest` 5 例）。
- `v0.14.29/167` 连续 3 轮全量回归全部通过（每轮 48 tests）：轮 1 单测 21.6s / 设备 130.6s；
  轮 2 2.4s / 120.2s；轮 3 2.6s / 107.0s；三轮 `Timed out waiting=0` / `YY-SKIP=0` /
  `FATAL EXCEPTION=0` / `播放停滞=0`。
- 证据：`full167-3rounds-status.txt`、`full167-round{1,2,3}-{unit,console}.txt`、
  `device-logs/full167-round{1,2,3}-5554.logcat.txt`。
- 产物：`YinYue-v0.14.29.apk` 29,536,045 字节，SHA-256
  `2c1bc34639471dc7ae364bf161c7462b6fdf76d7620293fe879fb4243fa733f6`。

### 2026-12-21 补充：旧日志（runtime_log.txt / runtime_live.txt，12-21 13:01 导出）复核 → 落日微醺门禁死锁

用户本轮附带的两份 `runtime_log.txt` / `runtime_live.txt` 是 **12-21 13:01 的旧导出**
（2079 行，最后一条 13:00:35；未含 22:xx 会话与 v0.14.29 运行）。其中除已修项
（20:08 伪直链 `.apk` URL、07:54/08:06 focus loss 停滞熔断、时长基准 232→254）外，
发现一条 **v0.14.29 仍然存在** 的兜底门禁死锁：

- 20:39:54~20:40:16《落日微醺》：竞速 kw 两连剔（254s/231s vs 238s）→ 慢轮#1 检测 3316ms
  `0 条可播` → 慢轮#2 `慢轮跳过：全局预算仅剩 -3ms`（因 round!=0，饥饿救场不触发）→
  `在途解析收尾 15505ms → 0 条可播`（5 条候选全部 `resolve ... failed 20007ms timedOut=true`）→
  `兜底门禁：仅跑 1 轮慢轮（<2），跳过 B站兜底直接终态/autoSkip` → `全部候选失败，用时 20012ms`
  → 2s 抖动重试（已被取代）。**全源解析超时后既无 B站兜底也无终态**，白等 20s + 重试。
- 根因：门禁只看 `slowRoundsRun>=2 || noRetryableCandidates(tried)`；在途收尾等完 15.5s
  证明全部未试候选的修复已失败（无在途、无可用缓存/锁），但 `tried` 不含它们 →
  仍判「候选未耗尽」→ 拦掉 B站兜底。

32. **在途收尾后无可重试候选视为候选耗尽，放行兜底门禁（v0.14.30/168）**：
    - `CandidateBootPolicy.retryableCandidatesLeft(candidates, tried, canRetry)`：
      是否还有「未试且仍可重试」的候选（在途解析中 / 有未被拒收的 combo 或锁）；
    - `PlaybackCoordinator` 兜底门禁前计算 `retryableLeft`；`noRetryable = noRetryableCandidates(...) || !retryableLeft`；
      当因 `!retryableLeft` 放行时日志 `在途收尾后已无可重试候选（已试 X/Y，慢轮轮次=1）→ 视同候选耗尽，放行兜底门禁`；
    - 不改兜底内容（仍走原 `playMvAudioFallback`）与任何恢复路径；新增 `AllSourcesTimeoutGateTest` 3 例。

### v0.14.30 验证

- 全量单测：**643 例**（app 515、core-domain 94、core-script 34），0 失败 / 0 跳过
  （新增 `AllSourcesTimeoutGateTest` 3 例）。
- `v0.14.30/168` 连续 3 轮全量回归全部通过（每轮 48 tests）：轮 1 单测 22.4s / 设备 118.3s；
  轮 2 2.9s / 119.9s；轮 3 2.8s / 122.0s；三轮 `Timed out waiting=0` / `YY-SKIP=0` /
  `FATAL EXCEPTION=0` / `播放停滞=0`。
- 证据：`full168-3rounds-status.txt`、`full168-round{1,2,3}-{unit,console}.txt`、
  `device-logs/full168-round{1,2,3}-5554.logcat.txt`。
- 产物：`YinYue-v0.14.30.apk` 29,536,041 字节，SHA-256
  `68192fe62fd6e8ec490b71548f3dfaa50f2ed820f29431f5ef116de857d5a726`。

### 2026-12-22 真机最新日志对账（runtime_log/live (4)，22:45:22 会话 pid 13925，v0.14.29）：

> 注：本轮用户附带的根目录 `runtime_log.txt`/`runtime_live.txt` 是 13:01 旧导出（内容止于 13:00:35）；
> 真正最新导出在 `C:/Users/52249/Downloads/runtime_log.txt`（22:46，3182 行），已归档为
> `log/runtime_log (4).txt` / `log/runtime_live (4).txt`。

**已证生效的新修复**：22:45:38 切《九张机》时，v0.14.28 在途收尾循环日志出现
`在途收尾尝试 kw 未成，继续等待下一条可播（已试 4/10，剩 15133ms，九张机）` →
下一轮命中正确 kw 244s → `起播 5347ms`；未再落到「全部候选失败 + 2s 抖动重试」。
（4 条 kw 错版 220/230/205/155s 连续被 244s 基准剔除，最终第 5 条 kw 正确流接播。）

**新发现严重问题：运行期共识把官网校准基准反向拉短 244s → 220s 并放行错版本**
- 22:45:50.745 previousTrack 回《九张机》：竞速 `毒池冠军降级：跳过已剔平台 kw（剔次=4）→ tx` →
  tx 流实测 220s；
- `22:45:51.998 运行期时长共识纠正基准：244s → 220s（实测 kw=220s, kw=230s, kw=205s, kw=155s, kw=244s, tx=220s）「九张机」→ 当前流放行`
  → **当前 tx 220s 错版本被直接放行**，且 `adoptRuntimeConsensus` 把会话表/实体表都改回 220s
  （后续再播《九张机》会将 244s 原唱判超差，反而放行 220s 短版）；
- 根因：`runtimeConsensusBaseline` 只要求 2 个不同平台在 2s 容差内吻合；kw 坏池 4 条短版与 tx 短版
  凑出 kw/tx 双平台 220s 簇，压过单条官网校准 244s；且没有「不得把基准拉短」的方向约束
  （与 `corroboratedBaseline` 已有的「绝不把基准拉短」不变量矛盾）。
- 测试缺陷：`DurationConsensusTest` 只测了向上纠正（232→254），没有向下集群/方向性用例。

33. **运行期共识只允许向上纠正，绝不把基准拉短（v0.14.31/169）**：
    - `DurationGuardPolicy.runtimeConsensusBaseline`：有当前基准时，共识代表值必须 `> currentBaselineMs`
      且差 `> CONSENSUS_MIN_BASELINE_GAP_MS`；`consensus <= currentBaselineMs` 直接返回 null。
    - 新增 `DurationConsensusTest` 3 例：九张机现场 244s 被 kw/tx 220s 簇不得拉短、双平台短共识不得采纳、
      相见恨晚 232→254 向上纠正回归保护。
    - 不改 `adoptRuntimeConsensus`/写库路径；不新增恢复路径。

### v0.14.31 验证

- 全量单测：**646 例**（app 518、core-domain 94、core-script 34），0 失败 / 0 跳过
  （新增 `DurationConsensusTest` 3 例）。
- `v0.14.31/169` 连续 3 轮全量回归全部通过（每轮 48 tests）：轮 1 单测 22.5s / 设备 122.6s；
  轮 2 3.0s / 125.9s；轮 3 2.8s / 126.8s；三轮 `Timed out waiting=0` / `YY-SKIP=0` /
  `FATAL EXCEPTION=0` / `播放停滞=0`。
- 证据：`full169-3rounds-status.txt`、`full169-round{1,2,3}-{unit,console}.txt`、
  `device-logs/full169-round{1,2,3}-5554.logcat.txt`。
- 产物：`YinYue-v0.14.31.apk` 29,536,045 字节，SHA-256
  `cdb7a7bd74e93713d3d8a3fe8fccbd5bb802dc0b65471fabbc834220217169fd`。

## 设备回归测试方案（2026-12-21 重写）

目标：模拟器回归必须覆盖真机已暴露过的全部路径，不再只跑“顺畅路径”。

1. **分层**：
   - L1 全量单测（JVM，631 例）：纯决策策略（`CandidateBootPolicy`/`DurationGuardPolicy`/
     `PlaybackRecoveryPolicy`/`PlaybackStartWaiter`/`PendingNowPlayingPolicy` 等）与解析器解析。
   - L2 设备 instrumented（`emulator-5554`，48 项；`am instrument -w -e yy.smoke.realNetwork true
     -e yy.stress.realNetwork true com.yinyue.player.test/androidx.test.runner.AndroidJUnitRunner`）。
   - L3 真实网络压力（`MultiSourceStressDeviceTest`，48 项之一）：8 个脚本资产、10 首五平台
     （kg/kw/mg/tx/wy）歌单，全链路真实网络。
2. **真机问题→设备用例映射**：
   - 切歌后焦点丢失被误判起播成功 → 压力场景 K（主动抢焦点 → `pausedByLoss=true` → 自动恢复）。
   - 时长基准错误/共识 → `RealDeviceScenarioDeviceTest` 共识写表 + `DurationConsensusTest`（含 2026-12-21 真机《九张机》向下集群不得拉短 3 例）。
   - 慢轮原唱优先 → `RealDeviceScenarioDeviceTest` 原唱层 + `WarmSlowOriginalPriorityTest`。
   - 切歌瞬间界面滞后/旧歌词 → 压力场景 J + `PendingNowPlayingPolicyTest`。
   - 三连 NEXT 下标被拉回 → 压力场景 G + `RapidNextDeviceTest`。
   - 自然续播 → 压力场景 E（尾部 seek 到剩 2s → 15s 内续播起播 ≤ 5s）。
   - wy 链接永远缺失 → `WyWebSearchFallbackParseTest` 2 例 + 压力场景每首五平台断言。
   - 全源解析 20s 超时后门禁死锁 → `AllSourcesTimeoutGateTest` 3 例（旧日志《落日微醺》复核）。
   - 基准校准晚到误剔 → `LateBaselineRescueTest` 5 例（真机《九张机》对账）。
   - 在途收尾只取 first 后放弃 → `InflightSettleLoopTest` 4 例（真机《九张机》对账）。
   - 其他历史用例：车机同步 8、队列路由 8、竞速预算/调度 7、时长归属/基准 4、占位源 3、
     媒体键恢复 1、并发脚本引擎 1 等。
3. **通过门槛**：
   - 三轮连续全过（每轮：全量单测 rc=0 + 设备 `OK (48 tests)`，rc=0）；
   - 每轮 logcat：`Timed out waiting=0`、`YY-SKIP=0`、`FATAL EXCEPTION=0`、`播放停滞=0`；
   - 压力场景：`压力队列 10 首` 每首五平台、缩放/切歌耗时 ≤ 5000ms、命令派发 ≤ 1000ms、
     `INSTANT_UI lyricNull=true`、`FOCUS_LOSS pausedByLoss=true` 后 15s 内自动恢复。
4. **环境前置**：模拟器冷启动后先确认 `wlan0` 有 `10.0.2.16/24` 且 `ping 8.8.8.8` 通；
   否则 `adb root` + `adb shell cmd wifi connect-network AndroidWifi open` 后再跑。

## 待观察

- v0.14.27 模拟器压力场景为 **7 个引擎**（8 个脚本资产中 `huaiban_beta5.js` 自检误拉
  新版本 v1.3.0 后自锁不初始化，日志 `禁用未就绪音源 花瓣源…`）；如需 8/8 或 10 个引擎，
  需提供可初始化版本的花瓣源脚本（或补 2 个有效脚本资产）。
- 起播耗时仍受外部脚本源首包/网络波动影响：2026-12-19 `v0.14.2/140` 真实网络冒烟首曲 `4306ms` 起播脚本源 `kw@128k`；弱网下《勇气》解析多次超时/失败（单次解析 7~20s），真实车机弱网下仍需观察是否出现 >15s。
- 第 1~4 类问题的模拟器侧已全部收敛：2026-12-19 `v0.14.2/140` 模拟器 42/42 设备用例通过（含真实网络冒烟未跳过：连切三连逐次前进、冒烟窗口 B 站兜底 0 次、尾部剩 2s 自动续播、暂停/恢复播放键不回退）。真实车机媒体键协议、整队列表与进度同步、外放、断网兜底、B 站兜底真实网络路径仍需真机日志确认。
- 旧 pdone 四个源在当前网络下仍失效，属外部源接口/域名问题；UI 已保留推荐活跃源路径。
- 抖音兜底导入仍是后续独立收敛项。
- 2026-12-19 真实网络冒烟中《勇气》在弱网下 `kw 268s` / `tx 218s` 候选均被 ±5s 时长校验相对查找表 `237s` 剔除（未触发 B站兜底）；需继续核对该曲各平台实际时长/版本与弱网重试最终落入源，避免错版本/网络抖动被误判为可用。~~另 `RealNetworkSmokeDeviceTest` 的 `awaitStarted` 目前仍可能被“剔除后仍在播且 `switching=false` + 旧 `linksSummary`”路径提前满足~~ → v0.14.18 已收口（见 2026-12-20 收口第 13 条）。
- v0.14.26 的两项用户报告修复（慢轮原唱优先、切歌瞬间界面先切）在 v0.14.27 的设备用例
  中已有确定性覆盖（`RealDeviceScenarioDeviceTest` 原唱层 + 压力场景 J `INSTANT_UI`）；真机对账仍需一次：
  ① 《相见恨晚》两次播放日志出现 `慢轮原唱层命中：…`（或 `慢轮原唱层无结果 → 回退全量池`）；
  ② 点下一首后界面标题/歌词立即切到新曲（不再挂着上一首歌词）。
  另：232s 这个错误的《相见恨晚》基准仍可能来自查找表/实体持久值，待真机日志确认
  `标准时长查找表命中` 的基准来源是否也需要纠错。
- v0.14.25/163 的设备回归只在 `emulator-5554` 单台执行（46 项，连续 3 轮）；上一版
  `v0.14.17/155` 的三台 AVD 连续 3 轮结论仍见 `full155-*`，后续如需三台一致结论需补跑。
- v0.14.26 轮 1 的 `RealNetworkSmokeDeviceTest` 失败为系统意外下发媒体键 `STOP`
  （12:59:01.367，起播后 24ms；日志无任何应用侧触发），轮 1 单独复跑通过；若后续回归再现
  同款失败，需排查模拟器/系统媒体会话的 STOP 来源。
- v0.14.23 的三处修复（focus loss 起播误判、三连 NEXT 下标拉回、慢轮期间本链已就绪）
  在 5554 三轮回归里**未被真实触发**（`播放停滞=0`、`慢轮期间本链流已就绪=0`）；
  真机实测仍需一次对账，确认：① 切歌后 focus loss 不再被记成起播成功（不再 15s 后熔断）；
  ② 三连 NEXT 逐次前进不被旧链拉回；③ 慢轮日志出现 `慢轮期间本链流已就绪，提前收口`。
- **模拟器网络坑（v0.14.23 实测）**：AVD 冷启动后偶发 eth0/wlan0 全 DOWN（`ip route` 空、
  `ping 8.8.8.8` → `Network is unreachable`）→ 所有联网用例失败（预热 0 源 + 首曲 30s 未起播）。
  修复方式：`adb root` + `adb shell cmd wifi connect-network AndroidWifi open`（需 root；
  普通 shell 会报 `SecurityException: Uid 2000 does not have access to connect-network`）。
