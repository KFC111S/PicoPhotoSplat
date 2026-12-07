package com.jiarui.photosplat.content

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatModel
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

    // 调试入口：adb shell am start ... -e autoOpen tree 直接进入模型 Stage，无需在头显里点击。
    val autoOpen = remember {
        (context as? Activity)?.intent?.getStringExtra(SplatCatalog.EXTRA_AUTO_OPEN)
    }
    LaunchedEffect(autoOpen) {
        val model = SplatCatalog.byId(autoOpen) ?: return@LaunchedEffect
        delay(1200)
        val bundle = Bundle().apply { putString(SplatCatalog.KEY_MODEL_ID, model.id) }
        navigator.openStage(SplatCatalog.STAGE_ID, StageStyle.Mixed, bundle)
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
                    text = "PhotoSplat 空间画廊",
                    fontSize = 44.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.labelPrimary,
                )
                Text(
                    text = "照片 → SHARP 重建 → 在空间中 3D 查看",
                    fontSize = 24.sp,
                    color = colors.labelSecondary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = {
                    navigator.openWindowContainer(SplatCatalog.UPLOAD_CONTAINER_ID, "upload", null)
                }) {
                    Text("生成", fontSize = 22.sp)
                }
                Button(onClick = {
                    scope.launch {
                        // 先切 Full Space（手势需要），等空间切换完成再开窗口，
                        // 否则 WebView 会在切换过程中加载导致视频初始化失败。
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
            items(SplatCatalog.models, key = { it.id }) { model ->
                ModelCard(
                    model = model,
                    onOpen = {
                        val bundle = Bundle().apply { putString(SplatCatalog.KEY_MODEL_ID, model.id) }
                        scope.launch {
                            // 已在 Stage 里换模型时先关闭再重开，保证内容按新的 bundle 重建。
                            navigator.closeStage()
                            navigator.openStage(SplatCatalog.STAGE_ID, StageStyle.Mixed, bundle)
                        }
                    },
                )
            }
        }
        Text(
            text = "点击模型会进入沉浸查看：模型悬浮在房间里，可走近绕行；画廊窗口保持打开。",
            fontSize = 20.sp,
            color = colors.labelTertiary,
        )
    }
}

@Composable
private fun ModelCard(model: SplatModel, onOpen: () -> Unit) {
    val context = LocalContext.current
    val colors = PicoTheme.colorScheme
    val thumbnail = remember(model.id) {
        runCatching {
            context.assets.open(model.thumbAsset).use(BitmapFactory::decodeStream)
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .background(Color(0xFF1B1B1F), RoundedCornerShape(16.dp)),
            ) {}
        }
        Text(
            text = model.title,
            fontSize = 28.sp,
            fontWeight = FontWeight.Medium,
            color = colors.labelPrimary,
        )
        Text(
            text = "${model.subtitle} · ${model.gaussianCount} 高斯点",
            fontSize = 18.sp,
            color = colors.labelSecondary,
        )
        Button(onClick = onOpen) {
            Text("在空间中打开", fontSize = 20.sp)
        }
    }
}
