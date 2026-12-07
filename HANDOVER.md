# PicoPhotoSplat 开发交接文档

> 最后更新：2026-12-07。新会话先读这个文件即可接上全部上下文。

## 一、项目背景
参加 **PICO Space Program** 比赛（截止 2026-12-19 09:00），赛道：**Spatial 空间应用创作（Android Spatial SDK）**。
产品逻辑：照片/视频 → 服务端 SHARP 重建高斯模型 → 在 PICO 空间里 3D 查看。
Unity 版（f:/JR/Project/Gaussian Splatting）只做效果模板和服务器管线参考，不用于本赛道。

## 二、当前架构（2026-12-07 重构）
- **外壳**：PICO Spatial SDK 6.1.9，Kotlin + Jetpack Compose
- **两个空间容器**：
  - `DefaultWindowContainer` = 画廊页面（2D 窗口，Shared Space）
  - `Stage("ModelStage")` = 模型查看（无边界，Full Space，不受窗口裁剪）
- **3DGS 渲染**：SDK 原生 `GaussianSplattingComponent` + `GaussianSplattingResource`，放在 `SpatialView` 里
  - 支持 .spz/.ply/.sog/.spz4
  - 资源加载走 `LoadType.FROM_ASSETS`（assets 内路径，如 viewer/tree.spz）

### 为什么弃用 SplatKit（重要）
实测 SplatKit 0.1.0-beta.3 在 WindowContainer 里**只出帧不显影**：
- `BufferQueueProducer ... SurfaceView[...]#2 ... w*h = 2750*1875`（surface 已连接）
- `SplatKit: Vulkan GPU frame: resident 958139`、`stats fps=62 drawn=90707`（确实在渲染）
- 但窗口里始终黑屏 → SurfaceView 是独立 layer，不参与空间窗口合成
结论：**空间窗口容器里不要用 SurfaceView**，用 SDK 的 `SpatialView` 承载 3D。
SplatKit 依赖暂时留在 build.gradle.kts 兜底，确定不用后可移除（APK 84MB 大头是它的 .so）。

## 三、关键文件
| 文件 | 说明 |
|---|---|
| app/src/main/java/com/jiarui/photosplat/Main.kt | mainApp：DefaultWindowContainer(画廊) + Stage(ModelStage) |
| .../content/GalleryPage.kt | 画廊窗口；点卡片 `closeStage()` + `openStage(STAGE_ID, StageStyle.Mixed, bundle)` |
| .../content/ModelStagePage.kt | Stage 内容：SpatialView + 3DGS + AttachmentPanel 控制面板 |
| .../data/SplatCatalog.kt | 模型清单、STAGE_ID、EXTRA_AUTO_OPEN、SplatStore(assets→filesDir) |
| .../platform/LaunchActivity.kt | 默认窗口 SpatialLaunchActivity 子类 |
| app/src/main/AndroidManifest.xml | 只剩 LaunchActivity（默认窗口 YourPlanarWindowContainer） |
| app/src/main/assets/viewer/tree.spz | 秋日大树（96 万点，13MB） |
| app/src/main/assets/gallery/desk.spz, lake.spz | 办公室/湖畔（各约 100 万点） |
| app/src/main/assets/gallery/*.jpg | 画廊缩略图 |

## 四、SpatialView + 3DGS 关键写法
```kotlin
SpatialView(
    modifier = Modifier.fillMaxSize(),
    attachments = { AttachmentPanel(id = "panel") { /* Compose UI */ } },
    initial = { content, attachments ->
        val res = withContext(Dispatchers.IO) {
            GaussianSplattingResource("viewer/tree.spz", LoadType.FROM_ASSETS)
        }
        val node = Entity()
        node.components[GaussianSplattingComponent::class.java] = GaussianSplattingComponent().apply {
            gaussianSplattingResource = res
        }
        content.addEntity(node)
        val bounds = node.getVisualBounds(null)   // center / halfExtent
        // 按包围盒缩放到目标尺寸，再放到房间锚点
    },
)
```
坐标：Stage 原点在地面，y≈1.3 是视线高度；示例见 SDK 教程 Stage 3。
模型摆位参数在 ModelStagePage.kt 顶部：`ANCHOR = (0, 1.25, -2.2)`、`TARGET_SIZE_METERS = 1.6`。

## 五、构建与调试（终端命令）
```bash
cd E:/anzhuo/PicoPhotoSplat
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop com.jiarui.photosplat
adb shell am start -n com.jiarui.photosplat/.platform.LaunchActivity --es autoOpen tree
adb logcat -d | grep -E "PhotoSplat:"
```
调试自动进入：Intent extra `autoOpen=<modelId>`（tree/desk/lake），免去找卡片点击。
设备断开时先 `adb kill-server; adb start-server`；头显休眠会掉连接。

## 六、当前状态与下一步
- [x] 模板构建通过、SplatKit 集成验证（结论：窗口内不可用）
- [x] 多窗口画廊代码完成（2026-12-04）
- [x] 改用 SDK 原生 3DGS + Stage（2026-12-07，编译通过）
- [ ] **待真机验证**（设备断连，未安装）：
  1. Stage 打开后模型是否完整悬浮在房间、不被裁剪
  2. 控制面板 AttachmentPanel 位置/可读性
  3. Mixed 样式下模型与真实环境融合是否正常
- [ ] 比赛硬性项：**多窗口**（Stage 打开时画廊窗口必须保留，交互体验 15 分）
- [ ] 3D 交互：抓取/旋转/远近（目前只有 缩小/放大/适应 按钮）
- [ ] 照片上传流程（POST /v1/generate → 轮询 /v1/status/{id} → 下载 _core.ply → 转 spz）
- [ ] 30 分钟稳定性测试
- [ ] **GitHub 仓库 + Commit ID**（当前目录不是 git 仓库，必须做）
- [ ] 提交材料：图标 1024×1024、海报 2560×1440 + 1024×1024、详情图 2560×1440（单文件 ≤4~5MB）

## 七、比赛规则要点（pico-space-program-rules.pdf）
- 准入：可安装启动退出、核心功能真实可用、连续 30 分钟无崩溃卡死、无严重问题、无侵权、材料齐全
- 评分：创新 25 / 界面视觉 15 / 交互体验 15 / 功能设计 25 / 完成度 10 / 路演 10
- 交互体验明确「**多窗口是基本要求**」，并看 3D 内容、空间交互、空间音频、MR 特性
- 赛道归属看开发模式与核心体验，**不能仅凭是否能进 Full Space 判断** → 用 Stage 不改变归属
- 开源/可二次开发有额外加分

## 八、其他注意事项
- 服务器 192.168.5.61:8765（api_server.py）：/v1/latest、/v1/models/<id>_core.ply
- PICO 设备名 PB3A10MGL9240007B（USB 直连）
- 空间显示内容无法截屏（screencap 失败），只能靠日志 + 人眼看
- SDK 文档在 C:/Users/MirageLab/AppData/Local/PICO/sdk/6.1/agent-vault/spatial/
- 评委关注：多窗口（交互15分）、空间特性运用、30分钟稳定性、GitHub 仓库+Commit ID

## 九、2026-12-07 晚：本轮重要变更（覆盖前文部分描述）

### 已跑通
- 照片 → SHARP 重建 → 下载 PLY → Stage 查看，全链路真机验证通过（服务端 Tools/api_server.py，约 16s 出 1M 点）
- 浏览器窗口可打开 PC 版 B 站并播放视频（关键：主文档请求由应用自己按桌面请求头抓取，见下）
- OK 手势截图：取 <video> 原始帧，快门音 + 弹入动效，写入 DCIM/Screenshots
- git 仓库已初始化，首次提交 34e3fd0

### 浏览器 PC 版的关键做法
B 站会把移动 WebView 302 到 m 站。解决办法：
1. `shouldInterceptRequest` 拦截主文档 GET，用 HttpURLConnection 以桌面请求头自己抓 HTML
2. 处理 gzip（Content-Encoding），把 Set-Cookie 回灌 CookieManager
3. 拦截 `bilibili://` 等非 http scheme，避免"网页无法打开"
（仅主文档走自抓，子资源仍由 WebView 正常加载）

### 模型摆放（对齐 Unity `RemoteModelPicker.ApplyPlacement`）
- 枢轴（拍摄原点）锚到头显位置 + 水平朝向，只在打开/重新定位时取一次，不跟随头动
- 场景：1:1 真实比例，最近面 ≥1.6m；小物件：targetSize/maxDim
- 坐标：SHARP PLY 为 OpenCV（y 下 / z 前），内置 spz 已是 y 上，需按来源区分
- z 方向按模型中心 z 的符号决定是否翻转（生成模型 z>0、内置 spz z<0）
- 面板放在视线前方 1.2m、低于眼 0.5m（模型下方），随缩放/重新定位更新
- 缩放上限 2.5×；面板实体必须 destroy，否则会残留挡住下一个模型

### 待办（优先级）
1. 推送到 GitHub（需要账号），拿到 Commit ID 填进比赛材料
2. 30 分钟稳定性：连续开关模型/浏览器、反复生成
3. 提交物料：图标 1024×1024、海报 2560×1440 + 1024×1024、详情图 2560×1440
4. B 站播放偶发失败时用"刷新"；不追求 100% 自动播放
5. 截图透明度/空洞属点密度限制，不要再调渲染参数

