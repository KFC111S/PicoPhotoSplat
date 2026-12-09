package com.jiarui.photosplat.data

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pico.spatial.ui.platform.containers.SpatialNavigator
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 气泡 UI 需要的全部状态，只读暴露给 Compose。 */
data class BubbleUiState(
    val visible: Boolean = false,
    val bitmap: Bitmap? = null,
    val phase: String = "",
    val generating: Boolean = false,
)

/**
 * 浏览器截图气泡的逻辑层。
 *
 * UI（AMBIENT Stage 里的 AttachmentPanel）只读 [state]、只调 [onGenerateClicked]，
 * 不持有任何业务逻辑。浏览器页面截图后调 [show]。
 */
object BubbleController {
    var state by mutableStateOf(BubbleUiState())
        private set

    /** 交给 UploadPage 的待处理图片路径；UploadPage 消费后清空。 */
    var pendingImagePath: String? = null
        private set

    fun show(bitmap: Bitmap) {
        state = BubbleUiState(visible = true, bitmap = bitmap)
    }

    fun dismiss() {
        state = state.copy(visible = false, generating = false, phase = "")
    }

    fun consumePendingImage(): String? = pendingImagePath?.also { pendingImagePath = null }

    /**
     * 点「生成」：把截图落到私有目录 -> 打开生成窗口。
     * 只做本地准备，网络重建交给 UploadPage 里的既有流程。
     */
    fun onGenerateClicked(scope: CoroutineScope, context: Context, navigator: SpatialNavigator) {
        if (state.generating) return
        val bitmap = state.bitmap ?: return
        state = state.copy(generating = true, phase = "准备图片…")

        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.filesDir, "uploads").apply { mkdirs() }
                    val file = File(dir, "bubble_${System.currentTimeMillis()}.jpg")
                    file.outputStream().use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    file
                }.getOrNull()
            }

            if (saved == null) {
                android.util.Log.e("PhotoSplat", "bubble save image failed")
                state = state.copy(generating = false, phase = "保存图片失败")
                return@launch
            }

            android.util.Log.i("PhotoSplat", "bubble image saved: ${saved.absolutePath}")
            pendingImagePath = saved.absolutePath
            state = BubbleUiState()

            // 之前进模型时被我们藏起来的窗口（画廊/浏览器等）在这里恢复，
            // 否则用户离开模型后可能一个窗口都不剩
            SpaceMode.takeHidden().forEach { id ->
                val restored = runCatching { navigator.restoreWindowContainer(id) }.getOrElse { false }
                if (!restored) runCatching { navigator.openWindowContainer(id, null, null) }
                android.util.Log.i("PhotoSplat", "bubble restore window $id = $restored")
            }

            navigator.openWindowContainer(SplatCatalog.UPLOAD_CONTAINER_ID, "upload", null)
        }
    }
}
