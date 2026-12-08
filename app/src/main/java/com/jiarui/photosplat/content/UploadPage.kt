package com.jiarui.photosplat.content

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.CutSession
import com.jiarui.photosplat.data.ModelSelection
import com.jiarui.photosplat.data.SharpClient
import com.jiarui.photosplat.data.SplatCatalog
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PhotoSplat"

/** 上传照片 -> SHARP 重建 -> 直接进入模型 Stage 查看。 */
@Composable
fun UploadPage() {
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()

    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var pickedName by remember { mutableStateOf("") }

    // 最近一次画线切割的结果，供后续图文生图使用
    val cutPreviewPath = CutSession.previewFile
    val cutPreview = remember(cutPreviewPath) {
        cutPreviewPath?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
    }
    var status by remember { mutableStateOf("选择一张照片，或在浏览器里 OK 截帧后用最新截图") }
    var busy by remember { mutableStateOf(false) }

    // Activity 选图结果回传
    androidx.compose.runtime.LaunchedEffect(com.jiarui.photosplat.platform.UploadPicker.uri) {
        val uri = com.jiarui.photosplat.platform.UploadPicker.uri ?: return@LaunchedEffect
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }.getOrNull()?.let {
            preview = it
            pickedName = uri.toString()
            status = "已选择照片，点「生成 3D」开始重建"
        }
    }

    fun startFrom(bitmap: Bitmap, source: String) {
        if (busy) return
        busy = true
        scope.launch {
            status = "上传中…"
            val jpeg = withContext(Dispatchers.IO) {
                java.io.ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    out.toByteArray()
                }
            }
            Log.i(TAG, "upload $source bytes=${jpeg.size}")

            val idResult = withContext(Dispatchers.IO) { SharpClient.generate(jpeg) }
            val id = idResult.getOrElse {
                status = "上传失败：${it.message}"
                busy = false
                return@launch
            }
            status = "重建中：$id"

            val waitResult = withContext(Dispatchers.IO) {
                SharpClient.waitReady(id) { s -> }
            }
            if (waitResult.isFailure) {
                status = "重建失败：${waitResult.exceptionOrNull()?.message}"
                busy = false
                return@launch
            }

            status = "下载模型…"
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val dest = File(dir, "$id.ply")
            val fileResult = withContext(Dispatchers.IO) { SharpClient.download(id, dest) }
            val file = fileResult.getOrElse {
                status = "下载失败：${it.message}"
                busy = false
                return@launch
            }

            // 保存原图作为画廊缩略图，方便之后从「我的作品」再次打开
            withContext(Dispatchers.IO) {
                runCatching { File(dir, "$id.jpg").writeBytes(jpeg) }
            }

            status = "完成：${file.name}（${file.length() / 1024} KB）"
            busy = false

            val bundle = Bundle().apply {
                putString("modelPath", file.absolutePath)
                putString("modelTitle", "我的重建")
            }
            ModelSelection.select(bundle)
            // Stage 已打开时原地换模型，保持初始空间位置；没打开才新建。
            if (!ModelSelection.stageOpen) {
                navigator.openStage(
                    SplatCatalog.STAGE_ID,
                    com.pico.spatial.ui.platform.containers.StageStyle.Mixed,
                    bundle,
                )
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF111114)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("拾境工作台 · 生成", fontSize = 36.sp, color = Color.White)
        Text(status, fontSize = 18.sp, color = Color(0xFF8CE0A0))

        if (preview != null || cutPreview != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                preview?.let { bmp ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("原图", fontSize = 16.sp, color = Color(0xFFB0B0B8))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "原图",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(180.dp),
                        )
                    }
                }
                cutPreview?.let { bmp ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("切割结果 · AI 改图素材", fontSize = 16.sp, color = Color(0xFF8CE0A0))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "切割结果",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(180.dp),
                        )
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                (context as? android.app.Activity)?.startActivityForResult(
                    android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(android.content.Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    },
                    com.jiarui.photosplat.platform.UploadPicker.REQUEST_CODE,
                )
            }) { Text("选择照片", fontSize = 20.sp) }
            Button(onClick = {
                // 用最近一次 OK 手势截取的画面
                val dir = File(context.filesDir, "captures")
                val latest = dir.listFiles()?.maxByOrNull { it.lastModified() }
                if (latest == null) {
                    status = "还没有截图"
                } else {
                    val bmp = BitmapFactory.decodeFile(latest.absolutePath)
                    if (bmp == null) {
                        status = "截图读取失败"
                    } else {
                        preview = bmp
                        pickedName = latest.name
                        status = "使用截图 ${latest.name}"
                    }
                }
            }) { Text("用最新截图", fontSize = 20.sp) }
            Button(
                onClick = {
                    val bmp = preview
                    if (bmp == null) {
                        status = "请先选择照片"
                    } else {
                        startFrom(bmp, pickedName)
                    }
                },
            ) { Text(if (busy) "处理中…" else "生成 3D", fontSize = 20.sp) }
            Button(onClick = { navigator.closeWindowContainer() }) { Text("关闭", fontSize = 20.sp) }
        }
    }
}