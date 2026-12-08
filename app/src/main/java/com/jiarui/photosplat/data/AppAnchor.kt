package com.jiarui.photosplat.data

import com.pico.spatial.core.math.Vector3

/**
 * 应用启动时头显的位姿（全局坐标）。
 *
 * Stage 的原点/朝向是"打开 Stage 那一刻"的头位，用户如果转头后再打开，
 * 照片和模型会跟着新朝向走。这里记住应用刚启动时的位置和朝向，
 * 在 Stage 里换算回这个锚点，保证每次都在同一个地方。
 */
object AppAnchor {
    var position: Vector3? = null
        private set
    var yaw: Float? = null
        private set

    val ready: Boolean
        get() = position != null && yaw != null

    fun set(position: Vector3, yaw: Float) {
        if (this.position == null) {
            this.position = position
            this.yaw = yaw
        }
    }
}
