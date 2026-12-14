# 虚拟屏（不打扰模式）可行性验证结论

>   2026-11-22，vivo V2464A / Android 16 (SDK 36) 实测。  
> 验证工具：`ProbeActivity`（临时调试入口，adb 拉起）+ PC 侧 adb。  
> 六步全部通过——**不打扰模式可行，但原设计文档有三处关键前提不成立**，按本文修正后再实施。

## 一、验证结果（六步全过）

| # | 验证项            | 结果 | 证据                                                                                    |
| - | -------------- | -- | ------------------------------------------------------------------------------------- |
| 1 | 建 720×1600 虚拟屏 | ✅  | displayId=3，`dumpsys display` 可见 `yuesu-background`                                   |
| 2 | 屏幕点亮           | ✅  | 挂 ImageReader 后 `state=ON`；不挂则 STATE_OFF，Activity 永远 pending                          |
| 3 | 在虚拟屏上启动 App    | ✅  | 系统设置 + **B 站**（第三方）都起来了                                                               |
| 4 | 读屏拿到真元素        | ✅  | B 站首页 **125 个元素**（DSH Go 实测 103，同量级）；设置页 47 个                                         |
| 5 | 注入点按           | ✅  | `input -d 3 tap 360 1001` 把设置从主页点进了 WLAN 页                                            |
| 6 | 截虚拟屏           | ✅  | `takeScreenshot(3)` 返回真内容（WLAN 页 + 坐标网格，89KB）；系统 `screencap -d 3` **不行**（"not valid"） |

全程物理屏停在验证页上，未被虚拟屏操作打扰。

## 二、原设计文档要改的三处

### 1. 建屏标志：必须带 `VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY`（Android 14+）

App 身份裸建 PUBLIC 屏直接被系统拒绝：

> Requires ADD_MIRROR_DISPLAY, CAPTURE_VIDEO_OUTPUT or CAPTURE_SECURE_VIDEO_OUTPUT  
> permission, or an appropriate MediaProjection token …  
> In order to create a virtual display that does not perform screen sharing (mirroring),  
> please use the flag **VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY**.

|             |                                                                                                                                                                          |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 实测 \`PUBLIC | OWN_CONTENT_ONLY\` 建屏成功，且**其他 App 照样能在上面启动、渲染、读屏、截屏、注入**——"own content" 限制实际拦的是「镜像主屏内容」，不是「只许 owner 的窗口」。DSH Go 说"PUBLIC 必须给"没错，但它漏了 Android 14+ 必须再叠加 OWN_CONTENT_ONLY。 |

### 2. 启动 App：`ActivityOptions.setLaunchDisplayId` 被 Permission Denial，Shizuku 是必需品

App 身份起 Activity 到副屏（`launchDisplayId=2/3`）直接被拒：

> Permission Denial: starting Intent … with launchDisplayId=3

只有 shell（uid 2000）能 `am start --display <id>`。实测 shell 身份持有 `CAPTURE_VIDEO_OUTPUT`、`MANAGE_ACTIVITY_TASKS`——这就是 DSH Go 把 Shizuku 当前置条件的真正原因。  
**修法**：`am start --display` 走 Shizuku（`newProcess`），App 自己那条路（公开 API + 悬浮窗 BAL 豁免）在 Android 16 上不成立。

### 3. 虚拟屏必须有 surface，否则是「关着的屏」

`surface=null` 时 `dumpsys display` 显示 `state OFF`、任务 `isSleeping=true`，读屏永远是 0 个窗口——第一轮验证就是这么失败的。  
**修法**：`ImageReader`（720×1600 RGBA_8888）+ **常驻排空线程**（acquire→close，16ms 轮询）。只留两帧缓冲且没人取帧时生产者会阻塞，整块屏冻在第一帧；排空线程是防冻死的，不是可选项。  
排空意味着拿不到帧缓存——**截屏只能走无障碍 `takeScreenshot(displayId)`**（原设计的 ImageReader 截图与 `screencap -d` 备选两条路都不成立：前者被排空掐死，后者对 App 自建屏报 not valid）。这条管线现有代码只差把 `Display.DEFAULT_DISPLAY` 换成参数。

## 三、其余核实通过的结论

- **读屏**：`getWindowsOnAllDisplays()`（API 30+）按 displayId 过滤，能拿到完整元素树。`getWindows()` 只看默认屏，原设计的「getWindows 按 displayId 过滤」写法无效。
- **注入**：`input -d <id> tap/swipe/keyevent` 全通（uid 2000 = Shizuku 非根模式等价）。
- **建屏不需要 Shizuku**（带 OWN_CONTENT_ONLY 后 App 身份可以建）；Shizuku 只承担「启动 App + 注入」两件事，比原设计预期的更轻。
- **density**：照物理屏 dpi 传（本机 480），720×1600 @ 480dpi 渲染正常。
- **多实例**：设置在物理屏已开任务的情况下，`am start --display 3` 在虚拟屏起了独立任务（Task #352 d2/d3），没有互踢。
- **回归**：ProbeActivity/shotOnDisplay 重构后全量测试 1600 项通过。

## 四、Phase 1 落地路径（修正版）

|   |   |
| - | - |

1. `BackgroundDisplay`：App 身份建屏（PUBLIC|OWN_CONTENT_ONLY，API≥34 自动带该标志的判断）+ ImageReader + 排空线程；`usable()` = 屏存在且 state==ON。
2. `ShizukuClient`：只包两条命令——`am start --display <id> -n <pkg>/<activity>` 与 `input -d <id> …`。超时/截断照 `Workbench.shell()` 口径。
3. `BackgroundDevice`：`readScreen` 走 `getWindowsOnAllDisplays()` 过滤；`screenshot` 走 `shotOnDisplay(displayId,…)`（已重构好）；tap 越界按 720×1600。
4. 租约拆双槽 + 审批 gate 显式传入后台 toolbox（设计评审里已指出的两处）。

## 五、还没验的（进 Phase 1 前补验）

- 中文输入：`input -d text` 不支持非 ASCII；ACTION_SET_TEXT 对虚拟屏节点是否生效未测。
- 灭屏/锁屏时虚拟屏是否还活着（`isSleeping` 的行为）——Phase 2 的验证项。
- 第三方输入框（微信搜索框）的输入链路在 720×1600 下的坐标换算。
- Shizuku 无线调试（非 root）模式下以上行为是否一致（本次用 PC adb 等价验证过，Shizuku 通道理论上相同）。
- ROM 杀进程后虚拟屏/排空线程的重建。
