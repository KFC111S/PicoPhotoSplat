package com.jiarui.photosplat.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 应用当前是否为了手势而打开了 Full Space（空白 Stage）。
 * 默认 false：保持 Shared Space，PICO 系统层和其他应用正常可见。
 */
object SpaceMode {
    var gestureMode by mutableStateOf(false)
        private set

    fun enter() {
        gestureMode = true
    }

    fun exit() {
        gestureMode = false
    }
}
