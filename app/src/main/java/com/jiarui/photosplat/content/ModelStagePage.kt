package com.jiarui.photosplat.content

import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatModel
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PhotoSplat"
private const val PANEL_ID = "model_panel"

/**
 * 与 Unity 版 RemoteModelPoller.ApplyPlacement 一致的摆放参数：
 * 把"拍摄原点"锚到头显位置并按 yaw 朝向，模型中心随之落在固定距离上。
 */
private const val TARGET_SIZE = 1.0f
private const val TARGET_DISTANCE = 1.0f
private const val SCENE_MIN_DISTANCE = 1.6f

private data class Placement(
    val scale: Float,
    val center: Vector3,
    val size: Vector3,
    val isScene: Boolean = false,
)

private data class HeadPose(val position: Vector3, val rotation: Quat)

@Composable
fun ModelStagePage(bundle: Bundle?) {
    val generatedPath = bundle?.getString("modelPath")
    val model = if (!generatedPath.isNullOrBlank()) {
        SplatModel(
            id = "generated",
            title = bundle?.getString("modelTitle") ?: "我的重建",
            subtitle = "刚生成的高斯模型",
            assetPath = generatedPath,
            thumbAsset = "",
            gaussianCount = "—",
            fromStorage = true,
        )
    } else {
        SplatCatalog.byId(bundle?.getString(SplatCatalog.KEY_MODEL_ID))
            ?: SplatCatalog.models.first()
    }
    ModelStage(model)
}

@Composable
private fun ModelStage(model: SplatModel) {
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val hmd = remember { HMDTrackingProvider() }

    var status by remember(model.id) { mutableStateOf("正在加载 ${model.gaussianCount} 高斯点…") }
    var zoom by remember(model.id) { mutableFloatStateOf(1f) }
    var entity by remember(model.id) { mutableStateOf<Entity?>(null) }
    var panelEntity by remember(model.id) { mutableStateOf<Entity?>(null) }
    var eye by remember(model.id) { mutableStateOf(Vector3(0f, 1.4f, 0f)) }
    var yaw by remember(model.id) { mutableFloatStateOf(0f) }
    var placement by remember(model.id) { mutableStateOf(Placement(1f, Vector3.ZERO, Vector3.ZERO)) }

    DisposableEffect(Unit) {
        hmd.start()
        onDispose {
            hmd.stop()
            entity?.destroy()
            entity = null
            // 面板也是我们自己加的实体，不销毁会留在 Stage 里挡住下一个模型
            panelEntity?.destroy()
            panelEntity = null
        }
    }

    fun applyTransform() {
        val node = entity ?: return
        val transform = node.components[TransformComponent::class.java] ?: return
        val s = placement.scale * zoom
        val forward = EulerAngles(0f, yaw, 0f).toQuat().rotateVector(Vector3(0f, 0f, -1f))

        // 数据朝向不一定一致（生成的模型 z 为正、内置 spz 为负），
        // 先按中心 z 的符号决定是否翻转 z，再把枢轴放到眼睛处测量真实包围盒。
        val zSign = if (placement.center.z >= 0f) -1f else 1f
        // 只有 SHARP 输出的 PLY 是 OpenCV 坐标（y 向下）；内置 spz 已经是 y 向上
        val ySign = if (model.fromStorage) -1f else 1f
        transform.setEulerAngles(EulerAngles(0f, yaw, 0f))
        transform.setScaleVector(Vector3(s, s * ySign, s * zSign))
        transform.setPosition(eye)

        val bounds = runCatching { node.getVisualBounds(null) }.getOrNull()
        val offset = if (bounds == null) {
            offsetFor(placement.center, placement.size, s)
        } else {
            // 最近的包围盒面沿视线方向的投影距离
            val toCenter = Vector3(
                bounds.center.x - eye.x,
                bounds.center.y - eye.y,
                bounds.center.z - eye.z,
            )
            val along = toCenter.x * forward.x + toCenter.y * forward.y + toCenter.z * forward.z
            val spread =
                kotlin.math.abs(forward.x) * bounds.halfExtent.x +
                    kotlin.math.abs(forward.y) * bounds.halfExtent.y +
                    kotlin.math.abs(forward.z) * bounds.halfExtent.z
            (if (placement.isScene) SCENE_MIN_DISTANCE else TARGET_DISTANCE) - (along - spread)
        }

        transform.setPosition(
            Vector3(eye.x + forward.x * offset, eye.y + forward.y * offset, eye.z + forward.z * offset)
        )

        // 面板放在模型下方：视线前方 1.2m、低于眼睛，避免挡住模型
        panelEntity?.components[TransformComponent::class.java]?.setPosition(
            Vector3(
                eye.x + forward.x * 1.2f,
                eye.y - 0.5f,
                eye.z + forward.z * 1.2f,
            )
        )
    }

    SpatialView(
        modifier = Modifier.fillMaxSize(),
        attachments = {
            AttachmentPanel(id = PANEL_ID) {
                Column(
                    modifier = Modifier
                        .background(Color(0xCC17171B), RoundedCornerShape(24.dp))
                        .padding(horizontal = 28.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(model.title, fontSize = 40.sp, color = Color.White)
                    Text(
                        "${model.subtitle} · ${model.gaussianCount} 高斯点",
                        fontSize = 22.sp,
                        color = Color(0xB3FFFFFF),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { zoom = (zoom / 1.25f).coerceAtLeast(0.2f); applyTransform() }) {
                            Text("缩小", fontSize = 20.sp)
                        }
                        Button(onClick = { zoom = (zoom * 1.25f).coerceAtMost(2.5f); applyTransform() }) {
                            Text("放大", fontSize = 20.sp)
                        }
                        Button(onClick = { zoom = 1f; applyTransform() }) {
                            Text("适应", fontSize = 20.sp)
                        }
                        Button(onClick = {
                            scope.launch {
                                val pose = awaitHeadPose(hmd) ?: return@launch
                                eye = Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z)
                                yaw = pose.rotation.toEulerAngles().yaw
                                applyTransform()
                                Log.i(TAG, "recenter eye=$eye yaw=$yaw")
                            }
                        }) {
                            Text("重新定位", fontSize = 20.sp)
                        }
                        Button(onClick = { scope.launch { navigator.closeStage() } }) {
                            Text("退出", fontSize = 20.sp)
                        }
                    }
                    if (status.isNotEmpty()) {
                        Text(status, fontSize = 20.sp, color = Color(0xCCFFFFFF))
                    }
                }
            }
        },
        initial = { content, attachments ->
            Log.i(TAG, "${model.id} stage initial start")

            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    GaussianSplattingResource(
                        model.assetPath,
                        if (model.fromStorage) LoadType.FROM_STORAGE else LoadType.FROM_ASSETS,
                    )
                }
            }

            loaded.onFailure {
                Log.e(TAG, "${model.id} resource failed: ${it.message}", it)
                status = "加载失败：${it.message}"
            }

            loaded.onSuccess { resource ->
                val node = Entity()
                val splat = GaussianSplattingComponent()
                splat.gaussianSplattingResource = resource
                node.components[GaussianSplattingComponent::class.java] = splat
                content.addEntity(node)

                val pose = awaitHeadPose(hmd)
                if (pose != null) {
                    // 只用一次水平朝向，不做持续跟随；高度压到胸口，锚在站立点而不是眼睛点
                    eye = Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z)
                    yaw = pose.rotation.toEulerAngles().yaw
                } else {
                    Log.w(TAG, "${model.id} no hmd pose, using default eye")
                }

                val bounds = runCatching { node.getVisualBounds(null) }.getOrNull()
                val size = bounds?.size ?: Vector3.ZERO
                val center = bounds?.center ?: Vector3.ZERO
                placement = Placement(scaleFor(size), center, size, isScene(size))
                entity = node
                applyTransform()
                status = ""
                Log.i(
                    TAG,
                    "${model.id} mounted scale=${placement.scale} size=$size center=$center offset=${offsetFor(center, size, placement.scale)}",
                )
            }

            val gaze = EulerAngles(0f, yaw, 0f).toQuat().rotateVector(Vector3(0f, 0f, -1f))
            panelEntity = attachments.entity(PANEL_ID)
            panelEntity?.let {
                content.addEntity(it)
                // 面板位置统一在 applyTransform 里计算（放在模型下方）
                applyTransform()
            }
        },
        update = { _, _ -> applyTransform() },
    )
}

/** 场景按 1:1 真实比例，小物件按 TARGET_SIZE 归一化（同 Unity 版）。 */
private fun isScene(size: Vector3): Boolean =
    size.z > 5f || (size.x > 1.5f * size.y && size.z > 0.4f * size.x)

private fun scaleFor(size: Vector3): Float {
    val maxDim = if (maxOf(size.x, size.y) > 0.01f) maxOf(size.x, size.y) else size.z
    return if (isScene(size)) 1f else TARGET_SIZE / maxOf(0.01f, maxDim)
}

/** 让最近的内容落在 targetDistance（场景至少 sceneMinDistance）上。 */
private fun offsetFor(center: Vector3, size: Vector3, scale: Float): Float {
    if (size.z <= 0f) return TARGET_DISTANCE
    val isScene = size.z > 5f || (size.x > 1.5f * size.y && size.z > 0.4f * size.x)
    val nearLocal = maxOf(0.01f, center.z - size.z * 0.5f)
    return if (isScene) {
        maxOf(0f, SCENE_MIN_DISTANCE - scale * nearLocal)
    } else {
        TARGET_DISTANCE - scale * nearLocal
    }
}

private suspend fun awaitHeadPose(provider: HMDTrackingProvider): HeadPose? {
    repeat(40) {
        if (provider.supportState == DataProvider.SupportState.SUPPORTED) {
            val pose = provider.latestData.hmdPose
            if (pose.position != Vector3.ZERO) return HeadPose(pose.position, pose.rotation)
        }
        delay(50)
    }
    return null
}
