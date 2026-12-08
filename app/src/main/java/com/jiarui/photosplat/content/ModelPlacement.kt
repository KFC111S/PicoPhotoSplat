package com.jiarui.photosplat.content

import androidx.compose.ui.unit.Density
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.PhysicalLengthConverter
import kotlin.math.sqrt
import kotlinx.coroutines.delay

/** 与 Unity 版 RemoteModelPoller.ApplyPlacement 一致的摆放参数。 */
internal const val TARGET_SIZE = 1.0f
internal const val TARGET_DISTANCE = 1.0f
internal const val SCENE_MIN_DISTANCE = 1.6f

internal data class Placement(
    val scale: Float,
    val center: Vector3,
    val size: Vector3,
    val isScene: Boolean = false,
    /** 基准朝向下"近面到枢轴"的距离 / 缩放，用于免包围盒重算摆放距离。 */
    val nearUnit: Float = 0f,
)

internal data class HeadPose(val position: Vector3, val rotation: Quat)

internal fun distance(a: Vector3, b: Vector3): Float {
    val dx = a.x - b.x
    val dy = a.y - b.y
    val dz = a.z - b.z
    return sqrt(dx * dx + dy * dy + dz * dz)
}

internal fun lerp(a: Vector3, b: Vector3, t: Float): Vector3 =
    Vector3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t)

/** 场景按 1:1 真实比例，小物件按 TARGET_SIZE 归一化（同 Unity 版）。 */
internal fun isScene(size: Vector3): Boolean =
    size.z > 5f || (size.x > 1.5f * size.y && size.z > 0.4f * size.x)

internal fun scaleFor(size: Vector3): Float {
    val maxDim = if (maxOf(size.x, size.y) > 0.01f) maxOf(size.x, size.y) else size.z
    return if (isScene(size)) 1f else TARGET_SIZE / maxOf(0.01f, maxDim)
}

/** 让最近的内容落在 targetDistance（场景至少 sceneMinDistance）上。 */
internal fun offsetFor(center: Vector3, size: Vector3, scale: Float): Float {
    if (size.z <= 0f) return TARGET_DISTANCE
    val scene = isScene(size)
    val nearLocal = maxOf(0.01f, center.z - size.z * 0.5f)
    return if (scene) {
        maxOf(0f, SCENE_MIN_DISTANCE - scale * nearLocal)
    } else {
        TARGET_DISTANCE - scale * nearLocal
    }
}

/** Compose 像素坐标换算成物理米（与 SDK Free 3D Drag 示例一致）。 */
internal fun Float.pxToMeters(density: Density, converter: PhysicalLengthConverter): Float =
    with(density) { converter.dpToLength(toDp(), LengthUnit.Meters) }

internal suspend fun awaitHeadPose(provider: HMDTrackingProvider): HeadPose? {
    repeat(40) {
        val pose = provider.latestData.hmdPose
        if (pose.position != Vector3.ZERO) return HeadPose(pose.position, pose.rotation)
        delay(50)
    }
    return null
}
