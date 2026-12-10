package com.jiarui.photosplat.content

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.BubbleController
import com.jiarui.photosplat.data.CutRequest
import com.jiarui.photosplat.data.CutSession
import com.jiarui.photosplat.data.ModelSelection
import com.jiarui.photosplat.data.SharpClient
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.UploadController
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PhotoSplat"

/** 生成窗口：上传重建、画线切割、AI 图文生图都在这一页完成。 */
@Composable
fun UploadPage() {
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    // 状态与逻辑都在 Controller 里，UI 只读状态、只调方法
    val uploadController = remember { UploadController() }

    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var pickedName by remember { mutableStateOf("") }

    // 最近一次画线切割的结果，供后续图文生图使用
    val cutPreviewPath = CutSession.previewFile
    val cutPreview = remember(cutPreviewPath) {
        cutPreviewPath?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
    }
    var status by remember { mutableStateOf("选择一张照片，或在浏览器里 OK 截帧后用最新截图") }
    var busy by remember { mutableStateOf(false) }

    // 图文生图：提示词、改图结果、当前任务
    var prompt by remember { mutableStateOf("") }
    var editBusy by remember { mutableStateOf(false) }
    var editedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    // 切割画布（在生成窗口里直接画线）
    var cutMode by remember { mutableStateOf(false) }
    var cutBusy by remember { mutableStateOf(false) }
    var cutStatus by remember { mutableStateOf("") }
    var cutBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var cutTitle by remember { mutableStateOf("") }

    // 切割结果属于当前模型时优先用它当底图；否则用刚选的照片或模型缩略图
    val activePath = ModelSelection.bundle?.getString("modelPath")
    val activeId = activePath?.let { File(it).nameWithoutExtension.removeSuffix("_cut") }
    val editJobId = CutSession.jobId
        ?.takeIf { activeId == null || it == activeId }
        ?: activeId

    // 浏览器气泡带过来的截图：进页面就自动加载成预览
    LaunchedEffect(Unit) {
        val path = BubbleController.consumePendingImage() ?: return@LaunchedEffect
        val bmp = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path) }
        if (bmp != null) {
            preview = bmp
            pickedName = path
            status = "已载入浏览器截图，点「生成 3D」开始重建"
        } else {
            status = "截图读取失败"
        }
    }

    // Activity 选图结果回传
    LaunchedEffect(com.jiarui.photosplat.platform.UploadPicker.uri) {
        val uri = com.jiarui.photosplat.platform.UploadPicker.uri ?: return@LaunchedEffect
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }.getOrNull()?.let {
            preview = it
            pickedName = uri.toString()
            status = "已选择照片，点「生成 3D」开始重建"
        }
    }

    fun enterCut(id: String) {
        cutMode = true
        cutTitle = ModelSelection.bundle?.getString("modelTitle") ?: "我的重建"
        if (CutSession.jobId == id && CutSession.previewFile != null) {
            cutBitmap = runCatching { BitmapFactory.decodeFile(CutSession.previewFile!!) }.getOrNull()
        }
        if (cutBitmap == null) {
            cutBusy = true
            cutStatus = "生成预览…"
            scope.launch {
                val cutsDir = File(context.filesDir, "cuts").apply { mkdirs() }
                val previewFile = File(cutsDir, "$id.png")
                val r = withContext(Dispatchers.IO) { SharpClient.downloadPreview(id, previewFile) }
                if (r.isSuccess) {
                    cutBitmap = BitmapFactory.decodeFile(previewFile.absolutePath)
                    cutStatus = ""
                } else {
                    cutStatus = "预览失败：${r.exceptionOrNull()?.message}"
                }
                cutBusy = false
            }
        }
    }

    // Stage 里点「切割」后跳到这里，直接打开画布
    LaunchedEffect(CutRequest.jobId) {
        val id = CutRequest.consume() ?: return@LaunchedEffect
        enterCut(id)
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

    fun submitCut(id: String, x1: Float, y1: Float, x2: Float, y2: Float, keepPositive: Boolean) {
        if (cutBusy) return
        val dx = x2 - x1
        val dy = y2 - y1
        val horizontal = abs(dx) > abs(dy) * 1.5f
        val vertical = abs(dy) > abs(dx) * 1.5f
        val keepSide = when {
            horizontal -> if (keepPositive) "above" else "below"
            vertical -> if (keepPositive) "right" else "left"
            else -> if (keepPositive) "above" else "below"
        }

        cutBusy = true
        cutStatus = "切割中…"
        scope.launch {
            val cut = withContext(Dispatchers.IO) {
                SharpClient.cut2d(id, listOf(x1, y1, x2, y2), keepSide)
            }
            if (cut.isFailure) {
                cutStatus = "切割失败：${cut.exceptionOrNull()?.message}"
                cutBusy = false
                return@launch
            }

            val cutFile = File(context.filesDir, "models/${id}_cut.ply")
            val download = withContext(Dispatchers.IO) { SharpClient.downloadCut(id, cutFile) }
            if (download.isFailure) {
                cutStatus = "下载裁切模型失败：${download.exceptionOrNull()?.message}"
                cutBusy = false
                return@launch
            }

            cutStatus = "生成切割预览…"
            val cutsDir = File(context.filesDir, "cuts").apply { mkdirs() }
            val previewFile = File(cutsDir, "$id.png")
            val preview = withContext(Dispatchers.IO) { SharpClient.downloadPreview(id, previewFile) }

            CutSession.update(
                jobId = id,
                originalPath = File(context.filesDir, "models/$id.ply").absolutePath,
                cutModelPath = cutFile.absolutePath,
                previewFile = preview.getOrNull()?.absolutePath,
                title = cutTitle.ifBlank { "我的重建" },
            )
            cutBitmap = preview.getOrNull()?.let { BitmapFactory.decodeFile(it.absolutePath) }
            cutBusy = false
            cutStatus = "切割完成，可继续画线，或输入描述做 AI 改图"
            Log.i(TAG, "cut2d done id=$id keep=$keepSide line=($x1,$y1)-($x2,$y2)")

            // 下次打开 Stage 时用切割后的模型
            ModelSelection.select(
                Bundle().apply {
                    putString("modelPath", cutFile.absolutePath)
                    putString("modelTitle", cutTitle.ifBlank { "我的重建" })
                }
            )
        }
    }

    fun undoCut(id: String) {
        if (cutBusy) return
        cutBusy = true
        cutStatus = "撤销切割…"
        scope.launch {
            val reset = withContext(Dispatchers.IO) { SharpClient.resetCut(id) }
            if (reset.isFailure) {
                cutStatus = "撤销失败：${reset.exceptionOrNull()?.message}"
                cutBusy = false
                return@launch
            }
            CutSession.clear()

            val cutsDir = File(context.filesDir, "cuts").apply { mkdirs() }
            val previewFile = File(cutsDir, "$id.png")
            val preview = withContext(Dispatchers.IO) { SharpClient.downloadPreview(id, previewFile) }
            cutBitmap = preview.getOrNull()?.let { BitmapFactory.decodeFile(it.absolutePath) }
            cutStatus = "已恢复原始模型"
            cutBusy = false

            val original = File(context.filesDir, "models/$id.ply")
            if (original.isFile) {
                ModelSelection.select(
                    Bundle().apply {
                        putString("modelPath", original.absolutePath)
                        putString("modelTitle", cutTitle.ifBlank { "我的重建" })
                    }
                )
            } else {
                cutStatus = "找不到原始模型文件"
            }
        }
    }

    fun startEdit() {
        if (editBusy) return
        val text = prompt.trim()
        if (text.isEmpty()) {
            status = "先写一句想要的效果，例如：变成水彩画风格"
            return
        }
        val id = editJobId
        if (id == null) {
            status = "先上传照片并生成 3D，或先做一次切割"
            return
        }
        editBusy = true
        scope.launch {
            status = "AI 改图中…"
            val usingCut = CutSession.jobId == id && CutSession.previewFile != null
            val baseBytes = withContext(Dispatchers.IO) {
                val cutPath = CutSession.previewFile
                if (cutPath != null && usingCut) {
                    File(cutPath).readBytes()
                } else {
                    val bmp = preview
                    if (bmp != null) {
                        java.io.ByteArrayOutputStream().use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                            out.toByteArray()
                        }
                    } else {
                        File(context.filesDir, "models/$id.jpg")
                            .takeIf { it.isFile }?.readBytes()
                    }
                }
            }

            val edit = withContext(Dispatchers.IO) {
                SharpClient.edit(id, text, 0.55f, baseBytes, removeBg = usingCut)
            }
            val result = edit.getOrElse {
                status = "改图失败：${it.message}"
                editBusy = false
                return@launch
            }
            status = "改图完成，正在重建新场景…"

            val editDir = File(context.filesDir, "edits").apply { mkdirs() }
            val editedFile = File(editDir, "${result.id}.jpg")
            withContext(Dispatchers.IO) { SharpClient.downloadEdited(result.editedUrl, editedFile) }
            editedBitmap = BitmapFactory.decodeFile(editedFile.absolutePath)

            val wait = withContext(Dispatchers.IO) { SharpClient.waitReady(result.id) { _ -> } }
            if (wait.isFailure) {
                status = "重建失败：${wait.exceptionOrNull()?.message}"
                editBusy = false
                return@launch
            }

            status = "下载新模型…"
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val dest = File(dir, "${result.id}.ply")
            val file = withContext(Dispatchers.IO) { SharpClient.download(result.id, dest) }
                .getOrElse {
                    status = "下载失败：${it.message}"
                    editBusy = false
                    return@launch
                }
            withContext(Dispatchers.IO) {
                runCatching { editedFile.copyTo(File(dir, "${result.id}.jpg"), overwrite = true) }
            }

            status = "新场景完成：${file.name}（${file.length() / 1024} KB）"
            CutSession.clear()
            cutMode = false
            cutBitmap = null
            cutStatus = ""
            editBusy = false
            val bundle = Bundle().apply {
                putString("modelPath", file.absolutePath)
                putString("modelTitle", "AI 新场景")
            }
            ModelSelection.select(bundle)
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
        // 风格化期间沿用原来的状态行文案，不额外增加元素
        Text(if (uploadController.isStyling) "上传中…" else status, fontSize = 18.sp, color = Color(0xFF8CE0A0))

        if (cutMode) {
            CutEditor(
                bitmap = cutBitmap,
                busy = cutBusy,
                status = cutStatus,
                canUndo = CutSession.jobId != null && CutSession.jobId == editJobId,
                onApply = { x1, y1, x2, y2, keep ->
                    val id = editJobId
                    if (id == null) {
                        cutStatus = "找不到任务 id"
                    } else {
                        submitCut(id, x1, y1, x2, y2, keep)
                    }
                },
                onUndo = {
                    val id = editJobId
                    if (id != null) undoCut(id)
                },
                onCancel = {
                    cutMode = false
                    cutStatus = ""
                },
            )
        } else if (preview != null || cutPreview != null || editedBitmap != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                preview?.let { bmp ->
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("原图", fontSize = 18.sp, color = Color(0xFFB0B0B8))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "原图",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.widthIn(max = 180.dp).aspectRatio(1f),
                        )
                    }
                }
                cutPreview?.let { bmp ->
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("切割结果 · AI 改图素材", fontSize = 18.sp, color = Color(0xFF8CE0A0))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "切割结果",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.widthIn(max = 180.dp).aspectRatio(1f),
                        )
                    }
                }
                editedBitmap?.let { bmp ->
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("AI 改图 · 新场景", fontSize = 18.sp, color = Color(0xFFFFC46B))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "AI 改图",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.widthIn(max = 180.dp).aspectRatio(1f),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = prompt,
                onValueChange = { prompt = it },
                singleLine = false,
                textStyle = TextStyle(color = Color.White, fontSize = 20.sp),
                decorationBox = { inner ->
                    if (prompt.isEmpty()) {
                        Text(
                            "描述想要的效果，例如：变成水彩画风格",
                            fontSize = 20.sp,
                            color = Color(0x66FFFFFF),
                        )
                    }
                    inner()
                },
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0xFF26262C), RoundedCornerShape(12.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
            if (!cutMode) {
                Button(
                    onClick = { editJobId?.let { enterCut(it) } },
                    enabled = editJobId != null && !cutBusy && !editBusy,
                ) {
                    Text("切割", fontSize = 20.sp)
                }
            }
            Button(onClick = { startEdit() }, enabled = !editBusy) {
                Text(if (editBusy) "改图中…" else "AI 改图并生成", fontSize = 20.sp)
            }
        }

        if (!cutMode) {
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
                        } else if (!uploadController.isStyling && !busy) {
                            // 后台先跑风格化，结果直接接上真实重建，界面不额外提示
                            uploadController.startStyling(bmp, prompt) { styled ->
                                startFrom(styled, pickedName)
                            }
                        }
                    },
                ) { Text(if (busy || uploadController.isStyling) "处理中…" else "生成 3D", fontSize = 20.sp) }
                Button(onClick = { navigator.closeWindowContainer() }) { Text("关闭", fontSize = 20.sp) }
            }
        }
    }
}

/** 在预览图上画线切割：画完直接在下方选择保留哪一侧。 */
@Composable
private fun CutEditor(
    bitmap: Bitmap?,
    busy: Boolean,
    status: String,
    canUndo: Boolean,
    onApply: (Float, Float, Float, Float, Boolean) -> Unit,
    onUndo: () -> Unit,
    onCancel: () -> Unit,
) {
    var start by remember { mutableStateOf<Offset?>(null) }
    var end by remember { mutableStateOf<Offset?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val hasLine = start != null && end != null &&
        (end!! - start!!).getDistance() > 40f

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("在图片上画线，选择保留哪一侧", fontSize = 22.sp, color = Color.White)
        if (status.isNotEmpty()) {
            Text(status, fontSize = 18.sp, color = Color(0xFF8CE0A0))
        }

        Box(
            modifier = Modifier
                .widthIn(max = 340.dp)
                .aspectRatio(1f)
                .background(Color(0xFF1A1A1E)),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "切割预览",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    if (busy) "生成预览中…" else "预览不可用",
                    modifier = Modifier.align(Alignment.Center),
                    fontSize = 24.sp,
                    color = Color(0xCCFFFFFF),
                )
            }

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(busy, bitmap) {
                        if (busy || bitmap == null) return@pointerInput
                        detectDragGestures(
                            onDragStart = { p ->
                                start = p
                                end = p
                            },
                        ) { change, _ ->
                            end = change.position
                            change.consume()
                        }
                    },
            ) {
                val s = start
                val e = end
                if (s != null && e != null) {
                    drawLine(
                        color = Color(0x55FF3B30),
                        start = s,
                        end = e,
                        strokeWidth = 22f,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = Color(0xFFFF5252),
                        start = s,
                        end = e,
                        strokeWidth = 7f,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (hasLine && !busy && canvasSize.width > 0) {
                val s0 = start!!
                val e0 = end!!
                val dx = e0.x - s0.x
                val dy = e0.y - s0.y
                val horizontal = abs(dx) > abs(dy) * 1.5f
                val vertical = abs(dy) > abs(dx) * 1.5f
                fun keepLabel(keep: Boolean): String = when {
                    horizontal -> if (keep) "保留上方" else "保留下方"
                    vertical -> if (keep) "保留右侧" else "保留左侧"
                    else -> if (keep) "保留这一侧" else "反向保留"
                }
                fun apply(keep: Boolean) {
                    val w = canvasSize.width.toFloat()
                    val h = canvasSize.height.toFloat()
                    onApply(
                        (s0.x / w).coerceIn(0f, 1f),
                        (s0.y / h).coerceIn(0f, 1f),
                        (e0.x / w).coerceIn(0f, 1f),
                        (e0.y / h).coerceIn(0f, 1f),
                        keep,
                    )
                }
                Button(onClick = { apply(true) }) {
                    Text(keepLabel(true), fontSize = 20.sp)
                }
                Button(onClick = { apply(false) }) {
                    Text(keepLabel(false), fontSize = 20.sp)
                }
                Button(onClick = {
                    start = null
                    end = null
                }) {
                    Text("重画", fontSize = 20.sp)
                }
            }
            if (canUndo) {
                Button(onClick = onUndo, enabled = !busy) {
                    Text("撤销切割", fontSize = 20.sp)
                }
            }
            Button(onClick = onCancel, enabled = !busy) {
                Text("关闭切割", fontSize = 20.sp)
            }
        }
    }
}
