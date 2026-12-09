package com.jiarui.photosplat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.content.BrowserPage
import com.jiarui.photosplat.content.GalleryPage
import com.jiarui.photosplat.content.ModelStagePage
import com.jiarui.photosplat.content.UploadPage
import com.jiarui.photosplat.data.BubbleController
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.stage.buildBubbleMesh
import com.jiarui.photosplat.stage.buildFlatDisc
import com.jiarui.photosplat.platform.BrowserContainerActivity
import com.jiarui.photosplat.platform.UploadContainerActivity
import com.pico.spatial.core.ecs.DrawOrderGroup
import com.pico.spatial.core.ecs.DrawOrderGroupComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val AMBIENT_BUBBLE_PANEL_ID = "browser_bubble"
private const val AMBIENT_BUBBLE_BAR_ID = "browser_bubble_bar"

/** 气泡用真实 3D 玻璃球（球壳 + 平面贴图）；出问题改 false 切回 2D 伪玻璃。 */
private const val USE_3D_GLASS = true

/** 图片贴在压扁的球面（透镜）上，边缘会有拉伸/弯曲；false 退回平面贴图。 */
private const val USE_LENS_IMAGE = true

/** 球壳基础半径（米）。 */
private const val SHELL_RADIUS = 0.16f

/**
 * 内芯圆盘半径（米）。球壳半径 0.16，取 0.15 —— 比球略小一圈，
 * 图片铺满整个气泡的正面，只留一圈很薄的玻璃边（和参考图一致）。
 */
private const val IMAGE_DISC_RADIUS = 0.15f

/** 球内薄雾球半径：略小于外壳（0.16），刚好贴在内壁内侧。 */
private const val HAZE_RADIUS = 0.155f

/** 截图贴到球面前要做旋转/镜像：球面 UV 和平面图坐标系不一致，先在这里摆正。 */
// 内芯现在是自己生成的圆盘网格（UV 是常规 u→右、v→上），不需要再旋转
private const val TEXTURE_ROTATE_DEG = 0f
private const val TEXTURE_MIRROR_X = false
private const val TEXTURE_FLIP_Y = false

/**
 * 球体内部的贴图：先裁成居中正圆，再按需要旋转 / 水平镜像，
 * 修正球面 UV 导致的 90° 旋转和镜像。
 */
private fun prepareBubbleTexture(src: android.graphics.Bitmap): android.graphics.Bitmap {
    // 不再用 clipPath 裁圆：圆外会留下 (0,0,0,0) 的透明黑，混进边缘就是那圈黑边。
    // 改成「中心方形填满 + 只削 alpha」，边缘始终是真实画面颜色。
    val size = minOf(src.width, src.height)
    val square = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
    android.graphics.Canvas(square).drawBitmap(
        src,
        android.graphics.Rect((src.width - size) / 2, (src.height - size) / 2, (src.width + size) / 2, (src.height + size) / 2),
        android.graphics.Rect(0, 0, size, size),
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG),
    )
    val masked = square
    val w = masked.width
    val h = masked.height
    val out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(out)
    val matrix = android.graphics.Matrix()
    if (TEXTURE_ROTATE_DEG != 0f) matrix.postRotate(TEXTURE_ROTATE_DEG, w / 2f, h / 2f)
    if (TEXTURE_MIRROR_X) matrix.postScale(-1f, 1f, w / 2f, h / 2f)
    // 上下颠倒：UV 原点差异，做一次垂直翻转
    if (TEXTURE_FLIP_Y) matrix.postScale(1f, -1f, w / 2f, h / 2f)
    canvas.drawBitmap(
        masked,
        matrix,
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG),
    )

    return out
}

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        // 默认窗口：画廊页面。
        DefaultWindowContainer {
            PicoTheme {
                GalleryPage()
            }
        }

        // 浏览器窗口：PC 版网页 + OK 手势截帧。
        WindowContainer(
            id = SplatCatalog.BROWSER_CONTAINER_ID,
            form = Form.Planar,
            defaultSize = WindowContainerSize(1.3f, 0.85f, 1.3f, LengthUnit.Meters),
            targetActivity = BrowserContainerActivity::class.java,
        ) {
            PicoTheme {
                BrowserPage()
            }
        }

        // 上传/生成窗口：照片 -> SHARP 重建 -> 模型 Stage。
        WindowContainer(
            id = SplatCatalog.UPLOAD_CONTAINER_ID,
            form = Form.Planar,
            defaultSize = WindowContainerSize(1.2f, 0.9f, 1.2f, LengthUnit.Meters),
            targetActivity = UploadContainerActivity::class.java,
        ) {
            PicoTheme {
                UploadPage()
            }
        }

        // 空白 Stage：浏览器打开时进入 Full Space，手部追踪（OK 手势）才有数据。
        // 这里同时挂载浏览器截图后的气泡面板：Stage 无边界，
        // 面板才能真正浮在浏览器窗口旁边的空间里（WindowContainer 内的 3D 内容会被裁掉）。
        Stage(id = SplatCatalog.AMBIENT_STAGE_ID) {
            PicoTheme {
                AmbientBubbleStage()
            }
        }

        // 模型查看 Stage：无边界，模型直接悬浮在空间里。
        Stage(id = SplatCatalog.STAGE_ID) {
            PicoTheme {
                ModelStagePage(bundle)
            }
        }
    }

/**
 * AMBIENT Stage 里的空间气泡面板。
 *
 * 面板内容是浏览器 OK 手势截到的画面 + 「生成」按钮；
 * 位置跟着头显走（视线右前方），显示与否由 [BrowserBubbleState] 决定。
 */
@Composable
private fun AmbientBubbleStage() {
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val density = androidx.compose.ui.platform.LocalDensity.current
    // 面板固定 300x300dp（正圆），换算成像素传给 AttachmentPanel
    val bubbleSizePx = with(density) { 300.dp.roundToPx() }
    // 3D 模式下隐形点击热区比球大一圈，方便点到
    val hitSizePx = with(density) { 360.dp.roundToPx() }
    val barWidthPx = with(density) { 300.dp.roundToPx() }
    val barHeightPx = with(density) { 64.dp.roundToPx() }

    var panelEntity by remember { mutableStateOf<Entity?>(null) }
    var barEntity by remember { mutableStateOf<Entity?>(null) }
    // 3D 玻璃球的根实体（球壳 + 贴图平面都挂在它下面）
    var glassRoot by remember { mutableStateOf<Entity?>(null) }
    // 贴图平面的材质，截图更新时换纹理
    var glassPlaneMaterial by remember { mutableStateOf<UnlitMaterial?>(null) }
    // 球壳网格：每帧 replaceWithMeshModel 做顶点级蠕动
    var bubbleShellMesh by remember { mutableStateOf<MeshResource?>(null) }
    // 内芯圆盘网格：同样每帧重建，边缘跟着外壳一起被「拉伸」
    var bubbleImageMesh by remember { mutableStateOf<MeshResource?>(null) }
    // UI 只读逻辑层状态，不持有任何业务状态
    val bubble = BubbleController.state

    SpatialView(
        modifier = Modifier.fillMaxSize(),
        attachments = {
            if (!USE_3D_GLASS) {
            // 兜底：2D 伪玻璃球（出问题时把 USE_3D_GLASS 改成 false 即可切回）
            AttachmentPanel(
                id = AMBIENT_BUBBLE_PANEL_ID,
                size = androidx.compose.ui.unit.IntSize(bubbleSizePx, bubbleSizePx),
            ) {
                // 尺寸锁死在最外层 300dp 的 Box 上；所有特效（含 border）都在内层 fillMaxSize，
                // 这样边框/渐变/描边都不可能把面板撑大，实体位置也就不会漂。
                Box(modifier = Modifier.size(300.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.1f))
                            .border(
                                width = 1.5.dp,
                                brush = Brush.linearGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.8f),
                                        Color.Transparent,
                                        Color.White.copy(alpha = 0.3f),
                                    ),
                                ),
                                shape = CircleShape,
                            )
                            .clickable {
                                BubbleController.onGenerateClicked(scope, context, navigator)
                            },
                    ) {
                    bubble.bitmap?.let { bitmap ->
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // 球面顶部反光（灵魂高光）：左上角径向渐变
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(Color.White.copy(alpha = 0.6f), Color.Transparent),
                                    center = Offset(80f, 80f),
                                    radius = 200f,
                                ),
                            ),
                    )
                    // 底部暗角：增加体积感，也给将来放文字/按钮留位置
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.4f)),
                                    startY = 300f,
                                ),
                            ),
                    )
                    }   // 内层球体
                }       // 外层固定尺寸 Box
            }           // AttachmentPanel
            } else {
                // 3D 模式：视觉是 3D 玻璃球，这里只叠两层 2D：
                // ① 球边缘的菲涅尔亮环（SDK 的 PBR 没有 IOR 参数，用渐变环模拟）
                // ② 球下方悬浮的胶囊操作栏
                AttachmentPanel(
                    id = AMBIENT_BUBBLE_PANEL_ID,
                    size = androidx.compose.ui.unit.IntSize(hitSizePx, hitSizePx),
                ) {
                    // 纯透明点击热区：不画任何弧线/描边，视觉全部交给 3D 球体
                    Box(
                        modifier = Modifier
                            .size(300.dp)
                            .clip(CircleShape)
                            .clickable {
                                BubbleController.onGenerateClicked(scope, context, navigator)
                            },
                    )
                }
                AttachmentPanel(
                    id = AMBIENT_BUBBLE_BAR_ID,
                    size = androidx.compose.ui.unit.IntSize(barWidthPx, barHeightPx),
                ) {
                    Box(
                        modifier = Modifier
                            .size(300.dp, 64.dp)
                            .clip(RoundedCornerShape(32.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .clickable {
                                BubbleController.onGenerateClicked(scope, context, navigator)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("点击生成", fontSize = 20.sp, color = Color.White)
                    }
                }
            }
        },
        initial = { content, attachments ->
            val entity = attachments.entity(AMBIENT_BUBBLE_PANEL_ID)
            panelEntity = entity
            entity?.let { content.addEntity(it) }
            // 使用者右前方。Stage 原点在地面，y 必须给视线高度（约 1.3m），
            // 之前给 y=0 实际摆在了右脚前方的地板上，所以看不见。
            entity?.components[TransformComponent::class.java]?.apply {
                // 浏览器窗口宽 1.3m：右边缘约 x=0.65，气泡中心再外推半个面板，落在窗口右侧外面；
                // 深度约 1.2m，跟窗口同一面，不要太近怼脸。
                setPosition(Vector3(0.95f, 1.15f, -1.2f))
                // 面板默认朝 +Z，142° 时看到的是背面（内容左右镜像），
                // 再转 180°（142 - 180 = -38°）让正面朝用户。
                setQuaternion(EulerAngles(0f, -38f, 0f).toQuat())
            }
            entity?.enabled = false
            android.util.Log.i("PhotoSplat", "ambient bubble panel entity=$entity")

            if (USE_3D_GLASS) {
                // 底部胶囊栏：和球同一个朝向，往下挪一点、稍微靠近用户
                val bar = attachments.entity(AMBIENT_BUBBLE_BAR_ID)
                barEntity = bar
                bar?.let { content.addEntity(it) }
                bar?.components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(0.95f, 0.92f, -1.16f))
                    setQuaternion(EulerAngles(0f, -38f, 0f).toQuat())
                }
                bar?.enabled = false

                // 玻璃壳 + 平面贴图：外壳给真实高光/环境反射，平面保证图片不变形
                val root = Entity()
                root.components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(0.95f, 1.15f, -1.2f))
                    setQuaternion(EulerAngles(0f, -38f, 0f).toQuat())
                }

                val drawOrderGroup = DrawOrderGroup.create()
                val glassMaterial = PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setOpacity(0.22f)
                    setRoughness(0.05f)
                    setMetallic(0f)
                    // 半透明层不写深度，否则会把后面同样半透明的图片挡掉
                    setDepthWrite(false)
                }
                // 球壳用可重建顶点的网格：每帧按噪声位移顶点，做真正的表面蠕动
                val shellMesh = MeshResource.createWithMeshModel(
                    buildBubbleMesh(SHELL_RADIUS, 0f),
                    null,
                    "bubble_shell",
                )
                bubbleShellMesh = shellMesh
                val shell = Entity()
                shell.components[ModelComponent::class.java] =
                    ModelComponent(shellMesh, glassMaterial)
                root.addChild(shell)

                // 内芯缩到 0.18m，绝对方角不露出球外；
                // 贴图带圆形 alpha 遮罩 + TRANSPARENT 混合，图片边缘自然融进球里
                // 用 Unlit：不受场景光照衰减影响，球内画面保持原亮度
                // 内芯半透明：透过图片能看到球壳的反光和背后的环境，更像「浸在玻璃里」。
                // 圆形是几何裁剪出来的，不需要 alpha 遮罩，所以不会出现黑边；
                // 渲染顺序由 DrawOrderGroup 固定，也不会和球壳互相插队。
                val planeMaterial = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setOpacity(0.75f)
                    setDepthWrite(false)
                }
                glassPlaneMaterial = planeMaterial
                // 内芯：纯平圆盘（z=0），铺满气泡正面，UV 按包围方形映射，画面不拉伸；
                // 网格会在主循环里按同样的波形重建，让图片边缘跟着球壳一起蠕动
                val imageMesh = MeshResource.createWithMeshModel(
                    buildFlatDisc(IMAGE_DISC_RADIUS),
                    null,
                    "bubble_image_disc",
                )
                bubbleImageMesh = imageMesh
                val plane = Entity()
                plane.components[ModelComponent::class.java] =
                    ModelComponent(imageMesh, planeMaterial)
                // 同一个 draw order group：order 小的后画、显示在前面。
                // 球壳 order=1（在前），内芯 order=2（在后），顺序固定，不受距离排序影响。
                plane.components[DrawOrderGroupComponent::class.java] =
                    DrawOrderGroupComponent(drawOrderGroup, 4)
                shell.components[DrawOrderGroupComponent::class.java] =
                    DrawOrderGroupComponent(drawOrderGroup, 1)
                root.addChild(plane)

                // 球内薄雾：贴着外壳内壁的半透明白球，盖在图片前面，
                // 让画面像「隔着一层介质」而不是实心贴纸
                val hazeMaterial = PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setOpacity(0.15f)
                    setRoughness(0.5f)
                    setMetallic(0f)
                    setDepthWrite(false)
                }
                val haze = Entity()
                haze.components[ModelComponent::class.java] =
                    ModelComponent(MeshResource.createSphere(HAZE_RADIUS), hazeMaterial)
                haze.components[DrawOrderGroupComponent::class.java] =
                    DrawOrderGroupComponent(drawOrderGroup, 3)
                root.addChild(haze)

                root.enabled = false
                content.addEntity(root)
                glassRoot = root
                android.util.Log.i("PhotoSplat", "3d glass root=$root")
            }
        },
    )

    // 截图更新时换纹理
    LaunchedEffect(bubble.bitmap) {
        val bmp = bubble.bitmap ?: return@LaunchedEffect
        val masked = withContext(Dispatchers.Default) { prepareBubbleTexture(bmp) }
        glassPlaneMaterial?.setBaseColorTexture(TextureResource.create(masked))
    }

    // 显隐 + 失重漂浮：玻璃球、热区、胶囊栏同步做轻微正弦起伏
    LaunchedEffect(Unit) {
        // 基准位置 / 朝向（球，以及下方的胶囊栏）
        val glassBase = Vector3(0.95f, 1.15f, -1.2f)
        val barBase = Vector3(0.95f, 0.92f, -1.16f)
        val baseYaw = -38f
        var frame = 0
        // 必须用「相对时间」：currentTimeMillis 已经是 1.7e9 秒的量级，
        // 转 Float 后精度只剩几十秒，每帧的增量会被浮点直接吃掉（动效看起来是静止的）
        val startMs = System.currentTimeMillis()
        android.util.Log.i("BubbleAnim", "anim loop started")
        while (true) {
            val visible = BubbleController.state.visible
            panelEntity?.enabled = visible
            barEntity?.enabled = visible
            glassRoot?.enabled = visible

            if (visible) {
                val time = (System.currentTimeMillis() - startMs) / 1000f
                // 上下 2cm、左右 8mm、相位错开，形成很慢的 8 字漂浮
                // 位移只留很小的一点（原来上下 5cm 像电梯，不是泡泡的感觉）
                val dy = kotlin.math.sin(time * 1.1f) * 0.012f
                val dx = kotlin.math.sin(time * 0.83f) * 0.006f
                // 主要是"晃"而不是"走"：yaw ±2.5°，侧倾 ±4°
                val yaw = baseYaw + kotlin.math.sin(time * 1.4f) * 2.5f
                val roll = kotlin.math.sin(time * 1.7f + 2.2f) * 4f
                val quat = EulerAngles(roll, yaw, 0f).toQuat()

                // 形状一直在变：三轴各自叠两个不同频率的正弦（不等比缩放），
                // 像肥皂泡被气流推着慢慢鼓动；叠加后不会周期性「回正」得太明显
                // 顶点级蠕动：球壳每 2 帧重建一次。
                // 内芯圆盘错开帧、且降到每 8 帧重建一次 —— 两个网格同帧重建会把渲染打乱。
                if (frame % 2 == 0) {
                    runCatching {
                        bubbleShellMesh?.replaceWithMeshModel(buildBubbleMesh(SHELL_RADIUS, time), null)
                    }.onFailure {
                        android.util.Log.e("PhotoSplat", "bubble shell mesh update failed", it)
                    }
                }
                // 用奇偶帧和球壳错开：两者都是每 2 帧更新（约 30fps，够顺滑），
                // 但永不同帧重建，避免渲染被打乱
                if (frame % 2 == 1) {
                    runCatching {
                        bubbleImageMesh?.replaceWithMeshModel(
                            buildFlatDisc(IMAGE_DISC_RADIUS, time = time),
                            null,
                        )
                    }.onFailure {
                        android.util.Log.e("PhotoSplat", "bubble image mesh update failed", it)
                    }
                }

                // 加异常保护：循环里一旦抛异常，协程会被静默取消，球就「死」住了
                runCatching {
                    glassRoot?.components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(glassBase.x + dx, glassBase.y + dy, glassBase.z))
                        setQuaternion(quat)
                    }
                }.onFailure {
                    android.util.Log.e("PhotoSplat", "bubble anim failed", it)
                }
                runCatching {
                    panelEntity?.components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(glassBase.x + dx, glassBase.y + dy, glassBase.z))
                        setQuaternion(quat)
                    }
                }.onFailure {
                    android.util.Log.e("PhotoSplat", "bubble panel anim failed", it)
                }
                barEntity?.components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(barBase.x + dx, barBase.y + dy, barBase.z))
                    setQuaternion(quat)
                }
                // 每 10 帧（约 0.16 秒）打一次采样，确认每一帧都在改 Transform
                frame++
                if (frame % 30 == 0) {
                    android.util.Log.i(
                        "BubbleAnim",
                        "y=${"%.4f".format(glassBase.y + dy)} yaw=${"%.2f".format(yaw)}",
                    )
                }
            }
            delay(16)
        }
    }
}
