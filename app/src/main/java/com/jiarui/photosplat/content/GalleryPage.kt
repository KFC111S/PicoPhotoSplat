package com.jiarui.photosplat.content

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.AppAnchor
import com.jiarui.photosplat.data.ModelSelection
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatModel
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 默认空间窗口：模型画廊。 */
@Composable
fun GalleryPage() {
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val colors = PicoTheme.colorScheme
    val scope = rememberCoroutineScope()

    // 记录应用启动时的头位：模型 Stage 的原点会跟着"打开 Stage 那一刻"的头位走，
    // 这里把应用刚启动的位置/朝向固定下来，Stage 里再换算回去。
    LaunchedEffect(Unit) {
        if (AppAnchor.ready) return@LaunchedEffect
        val hmd = HMDTrackingProvider()
        hmd.start()
        try {
            repeat(60) {
                val pose = hmd.latestData.hmdPose
                if (pose.position != Vector3.ZERO) {
                    AppAnchor.set(pose.position, pose.rotation.toEulerAngles().yaw)
                    android.util.Log.i(
                        "PhotoSplat",
                        "app anchor ${pose.position} yaw=${pose.rotation.toEulerAngles().yaw}",
                    )
                    return@LaunchedEffect
                }
                delay(50)
            }
        } finally {
            hmd.stop()
        }
    }

    // 调试入口：adb shell am start ... -e autoOpen tree 直接进入模型 Stage，无需在头显里点击。
    val autoOpen = remember {
        (context as? Activity)?.intent?.getStringExtra(SplatCatalog.EXTRA_AUTO_OPEN)
    }
    LaunchedEffect(autoOpen) {
        val model = SplatCatalog.byId(autoOpen) ?: return@LaunchedEffect
        delay(1200)
        val bundle = Bundle().apply { putString(SplatCatalog.KEY_MODEL_ID, model.id) }
        ModelSelection.select(bundle)
        navigator.openStage(SplatCatalog.STAGE_ID, StageStyle.Mixed, bundle)
        navigator.minimizeWindowContainer()
    }


    // 调试入口：-e autoOpenPath <本地 ply 绝对路径> 直接打开某个生成模型
    val autoPath = remember {
        (context as? Activity)?.intent?.getStringExtra("autoOpenPath")
    }
    LaunchedEffect(autoPath) {
        if (autoPath.isNullOrBlank()) return@LaunchedEffect
        delay(1200)
        val bundle = Bundle().apply {
            putString("modelPath", autoPath)
            putString("modelTitle", "我的重建")
        }
        ModelSelection.select(bundle)
        navigator.openStage(SplatCatalog.STAGE_ID, StageStyle.Mixed, bundle)
        navigator.minimizeWindowContainer()
    }

    // 调试入口：-e autoOpenBrowser true 直接打开浏览器窗口
    val autoBrowser = remember {
        (context as? Activity)?.intent?.getBooleanExtra("autoOpenBrowser", false) ?: false
    }
    LaunchedEffect(autoBrowser) {
        if (!autoBrowser) return@LaunchedEffect
        delay(600)
        navigator.openStage(SplatCatalog.AMBIENT_STAGE_ID, StageStyle.Mixed)
        com.jiarui.photosplat.data.SpaceMode.enter()
        delay(1500)
        val debugUrl = (context as? Activity)?.intent?.getStringExtra("browserUrl")
        val args = Bundle().apply { debugUrl?.let { putString("browserUrl", it) } }
        navigator.openWindowContainer(SplatCatalog.BROWSER_CONTAINER_ID, "browser", args)
    }

    // 本地生成的作品：画廊窗口常驻，定时扫描以免生成后不刷新
    var generated by remember { mutableStateOf(emptyList<SplatModel>()) }
    LaunchedEffect(Unit) {
        while (true) {
            generated = SplatCatalog.generatedModels(context)
            delay(3000)
        }
    }

    fun openModel(model: SplatModel) {
        val bundle = Bundle().apply {
            if (model.fromStorage) {
                putString("modelPath", model.assetPath)
                putString("modelTitle", model.title)
            } else {
                putString(SplatCatalog.KEY_MODEL_ID, model.id)
            }
        }
        ModelSelection.select(bundle)
        // Stage 已经打开时只换内容，保持初始空间位置不变；没打开才新建 Stage。
        if (!ModelSelection.stageOpen) {
            scope.launch {
                navigator.openStage(SplatCatalog.STAGE_ID, StageStyle.Mixed, bundle)
                // 画廊窗口会挡住 Stage 里的照片卡片，先最小化；退出 Stage 时恢复
                navigator.minimizeWindowContainer()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.fillPrimary)
            .padding(horizontal = 36.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "拾境工作台",
                    fontSize = 44.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.labelPrimary,
                )
                Text(
                    text = "图片 → 高斯场景 → 手势裁切 → AI 再创作",
                    fontSize = 24.sp,
                    color = colors.labelSecondary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = {
                    scope.launch {
                        // 先退出 Full Space 的模型 Stage，回到 Shared Space，
                        // 否则 PICO 系统界面会被 Full Space 挡住。
                        runCatching { navigator.closeStage() }
                        navigator.openWindowContainer(SplatCatalog.UPLOAD_CONTAINER_ID, "upload", null)
                    }
                }) {
                    Text("生成", fontSize = 22.sp)
                }
                Button(onClick = {
                    scope.launch {
                        // 先切 Full Space（手势需要），等空间切换完成再开窗口，
                        // 否则 WebView 会在切换过程中加载导致视频初始化失败。
                        runCatching { navigator.closeStage() }
                        navigator.openStage(SplatCatalog.AMBIENT_STAGE_ID, StageStyle.Mixed)
                        com.jiarui.photosplat.data.SpaceMode.enter()
                        delay(1500)
                        navigator.openWindowContainer(SplatCatalog.BROWSER_CONTAINER_ID, "browser", null)
                    }
                }) {
                    Text("浏览器", fontSize = 22.sp)
                }
            }
        }
        LazyVerticalGrid(
            modifier = Modifier.fillMaxWidth().weight(1f),
            columns = GridCells.Adaptive(minSize = 300.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Text(
                        text = "我的作品",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.labelPrimary,
                    )
                    if (generated.isEmpty()) {
                        Text(
                            text = "在「生成」窗口上传照片，重建完成后会出现在这里。",
                            fontSize = 18.sp,
                            color = colors.labelSecondary,
                        )
                    }
                }
            }
            items(generated, key = { it.id }) { model ->
                ModelCard(model = model, onOpen = { openModel(model) })
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    text = "示例模型",
                    fontSize = 30.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.labelPrimary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            items(SplatCatalog.models, key = { it.id }) { model ->
                ModelCard(model = model, onOpen = { openModel(model) })
            }
        }
        Text(
            text = "点击模型进入沉浸查看：单指捏合拖动、双手捏合缩放/旋转，画廊窗口保持打开。",
            fontSize = 20.sp,
            color = colors.labelTertiary,
        )
    }
}

@Composable
private fun ModelCard(model: SplatModel, onOpen: () -> Unit) {
    val context = LocalContext.current
    val colors = PicoTheme.colorScheme
    val thumbnail = remember(model.id, model.thumbFile) {
        runCatching {
            model.thumbFile?.let { decodeSampled(it) }
                ?: context.assets.open(model.thumbAsset).use(BitmapFactory::decodeStream)
        }.getOrNull()
    }

    Column(
        modifier = Modifier
            .background(colors.fillSecondary, RoundedCornerShape(24.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail.asImageBitmap(),
                contentDescription = model.title,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .clip(RoundedCornerShape(16.dp)),
                contentScale = ContentScale.Crop,
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF2B2340), Color(0xFF12141C))
                        ),
                        RoundedCornerShape(16.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("3D 高斯场景", fontSize = 22.sp, color = Color(0xCCFFFFFF))
                    Text("缩略图待生成", fontSize = 14.sp, color = Color(0x66FFFFFF))
                }
            }
        }
        Text(
            text = model.title,
            fontSize = 28.sp,
            fontWeight = FontWeight.Medium,
            color = colors.labelPrimary,
        )
        Text(
            text = if (model.gaussianCount.isBlank() || model.gaussianCount == "—") {
                model.subtitle
            } else {
                "${model.subtitle} · ${model.gaussianCount} 高斯点"
            },
            fontSize = 18.sp,
            color = colors.labelSecondary,
        )
        Button(onClick = onOpen) {
            Text("在空间中打开", fontSize = 20.sp)
        }
    }
}
/** 生成模型的缩略图按最长边 512 采样，避免大图解码卡住画廊。 */
private fun decodeSampled(path: String, maxSize: Int = 512): android.graphics.Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    while (bounds.outWidth / sample > maxSize || bounds.outHeight / sample > maxSize) {
        sample *= 2
    }
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}