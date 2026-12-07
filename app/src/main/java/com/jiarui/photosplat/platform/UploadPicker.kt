package com.jiarui.photosplat.platform

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 图片选择结果的中转（Activity onActivityResult -> Compose）。 */
object UploadPicker {
    const val REQUEST_CODE = 1001
    var uri: Uri? by mutableStateOf(null)
        private set

    fun set(value: Uri?) {
        uri = value
    }

    fun clear() {
        uri = null
    }
}
