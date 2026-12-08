package com.jiarui.photosplat.content

import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatModel
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTransformGesture
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.PhysicalLengthConverter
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
    /** 基准朝向下"近面到枢轴"的距离 / 缩放，用于免包围盒重算摆放距离。 */
    val nearUnit: Float = 0f,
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
    val context = LocalContext.current
    val density = LocalDensity.current
    val converter = LocalPhysicalLengthConverter.current

    var status by remember(model.id) { mutableStateOf("正在加载 ${model.gaussianCount} 高斯点…") }
    var zoom by remember(model.id) { mutableFloatStateOf(1f) }
    var entity by remember(model.id) { mutableStateOf<Entity?>(null) }
    var panelEntity by remember(model.id) { mutableStateOf<Entity?>(null) }
    var eye by remember(model.id) { mutableStateOf(Vector3(0f, 1.4f, 0f)) }
    var yaw by remember(model.id) { mutableFloatStateOf(0f) }
    var placement by remember(model.id) { mutableStateOf(Placement(1f, Vector3.ZERO, Vector3.ZERO)) }
    // 用户手势叠加量：世界位移（米）与相对基准朝向的旋转
    var userOffset by remember(model.id) { mutableStateOf(Vector3.ZERO) }
    var userRotation by remember(model.id) { mutableStateOf(Quat.identity()) }
    // 控制面板偏移（右/上，米）；默认关闭模型手势，避免误触选中模型
    var panelDragX by remember(model.id) { mutableFloatStateOf(0f) }
    var panelDragY by remember(model.id) { mutableFloatStateOf(0f) }
    var modelGestures by remember(model.id) { mutableStateOf(false) }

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
        val baseQ = EulerAngles(0f, yaw, 0f).toQuat()
        val forward = baseQ.rotateVector(Vector3(0f, 0f, -1f))
        val right = baseQ.rotateVector(Vector3(1f, 0f, 0f))
        val up = baseQ.rotateVector(Vector3(0f, 1f, 0f))

        // 数据朝向不一定一致（生成的模型 z 为正、内置 spz 为负），
        // 先按中心 z 的符号决定是否翻转 z；SHARP PLY 是 OpenCV（y 向下），内置 spz 已是 y 向上
        val zSign = if (placement.center.z >= 0f) -1f else 1f
        val ySign = if (model.fromStorage || model.yDown) -1f else 1f
        val scaleVec = Vector3(s, s * ySign, s * zSign)
        val fullQ = (userRotation * baseQ).normalize()

        val offset = if (placement.nearUnit != 0f) {
            if (placement.isScene) {
                maxOf(0f, SCENE_MIN_DISTANCE - s * placement.nearUnit)
            } else {
                TARGET_DISTANCE - s * placement.nearUnit
            }
        } else {
            offsetFor(placement.center, placement.size, s)
        }
        val basePos = Vector3(
            eye.x + forward.x * offset,
            eye.y + forward.y * offset,
            eye.z + forward.z * offset,
        )

        // 用户旋转/缩放以模型可视中心为枢轴，避免绕拍摄原点甩动
        val pivot = Vector3(
            placement.center.x * scaleVec.x,
            placement.center.y * scaleVec.y,
            placement.center.z * scaleVec.z,
        )
        val pivotBase = baseQ.rotateVector(pivot)
        val pivotNow = fullQ.rotateVector(pivot)

        transform.setQuaternion(fullQ)
        transform.setScaleVector(scaleVec)
        transform.setPosition(
            Vector3(
                basePos.x + userOffset.x + pivotBase.x - pivotNow.x,
                basePos.y + userOffset.y + pivotBase.y - pivotNow.y,
                basePos.z + userOffset.z + pivotBase.z - pivotNow.z,
            )
        )

        // 面板放在模型下方：视线前方 1.2m、低于眼睛；支持用户拖动并始终面向初始朝向
        panelEntity?.components[TransformComponent::class.java]?.apply {
            setQuaternion(baseQ)
            setPosition(
                Vector3(
                    eye.x + forward.x * 1.2f + right.x * panelDragX + up.x * panelDragY,
                    eye.y - 0.5f + right.y * panelDragX + up.y * panelDragY,
                    eye.z + forward.z * 1.2f + right.z * panelDragX + up.z * panelDragY,
                )
            )
        }
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(entity, modelGestures) {
                if (!modelGestures) return@pointerInput
                val target = entity ?: return@pointerInput
                detectSpatialTransformGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(target),
                    onTransformBegin = { Log.i(TAG, "gesture begin") },
                    onTransformEnd = {
                        Log.i(TAG, "gesture end offset=$userOffset zoom=$zoom rot=$userRotation")
                    },
                ) { value ->
                    var changed = false

                    // 视图局部坐标：x 向右、y 向下、z 为手势深度，统一换算成米后累加
                    val drag = value.dragAmount
                    if (drag.x != 0f || drag.y != 0f || drag.z != 0f) {
                        userOffset = Vector3(
                            userOffset.x + drag.x.pxToMeters(density, converter),
                            userOffset.y - drag.y.pxToMeters(density, converter),
                            userOffset.z + drag.z.pxToMeters(density, converter),
                        )
                        changed = true
                    }
                    if (value.scaleValue.isFinite() && value.scaleValue != 1f) {
                        zoom = (zoom * value.scaleValue).coerceIn(0.2f, 2.5f)
                        changed = true
                    }
                    if (value.rotation.degree.isFinite() && value.rotation.degree != 0f) {
                        userRotation = (value.rotation.toQuaternion() * userRotation).normalize()
                        changed = true
                    }
                    if (changed) applyTransform()
                }
            },
        attachments = {
            AttachmentPanel(id = PANEL_ID) {
                Column(
                    modifier = Modifier
                        .background(Color(0xCC17171B), RoundedCornerShape(24.dp))
                        .padding(horizontal = 28.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x22FFFFFF))
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    panelDragX = (panelDragX + dragAmount.x.pxToMeters(density, converter))
                                        .coerceIn(-0.9f, 0.9f)
                                    panelDragY = (panelDragY - dragAmount.y.pxToMeters(density, converter))
                                        .coerceIn(-0.7f, 0.7f)
                                    applyTransform()
                                }
                            }
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text("≡ 拖动面板", fontSize = 16.sp, color = Color(0x99FFFFFF))
                    }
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
                        Button(onClick = {
                            zoom = 1f
                            userOffset = Vector3.ZERO
                            userRotation = Quat.identity()
                            panelDragX = 0f
                            panelDragY = 0f
                            applyTransform()
                        }) {
                            Text("复位", fontSize = 20.sp)
                        }
                        Button(onClick = {
                            scope.launch {
                                val pose = awaitHeadPose(hmd) ?: return@launch
                                eye = Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z)
                                yaw = pose.rotation.toEulerAngles().yaw
                                zoom = 1f
                                userOffset = Vector3.ZERO
                                userRotation = Quat.identity()
                                panelDragX = 0f
                                panelDragY = 0f
                                applyTransform()
                                Log.i(TAG, "recenter eye=$eye yaw=$yaw")
                            }
                        }) {
                            Text("重新定位", fontSize = 20.sp)
                        }
                        Button(onClick = {
                            modelGestures = !modelGestures
                            Log.i(TAG, "model gestures=$modelGestures")
                        }) {
                            Text(if (modelGestures) "手势:开" else "手势:关", fontSize = 18.sp)
                        }
                        Button(onClick = { scope.launch { navigator.closeStage() } }) {
                            Text("退出", fontSize = 20.sp)
                        }
                    }
                    Text(
                        if (modelGestures) {
                            "模型手势已开：拖动/缩放/旋转 · 拖动手柄移动面板"
                        } else {
                            "模型已锁定 · 拖动手柄移动面板；点「手势:关」解锁 3D 交互"
                        },
                        fontSize = 18.sp,
                        color = Color(0x99FFFFFF),
                    )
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

                // 固定以 Stage 启动时的初始位置为锚点：Stage 原点在用户脚下、-Z 为初始朝向。
                // 不再在资源加载完成时读头位，避免用户在加载过程中移动/转头导致模型跳到别处。
                eye = Vector3(0f, 1.1f, 0f)
                yaw = 0f
                Log.i(TAG, "${model.id} fixed anchor eye=$eye yaw=$yaw")

                val bounds = runCatching { node.getVisualBounds(null) }.getOrNull()
                val size = bounds?.size ?: Vector3.ZERO
                val center = bounds?.center ?: Vector3.ZERO
                val scale = scaleFor(size)
                val scene = isScene(size)

                // 可交互：碰撞盒挂在可视中心上，作为模型的子实体。
                // 根实体是高斯渲染体本身，手势命中后按 TargetEntity.hit(root) 归属到模型。
                val collider = Entity()
                collider.components[TransformComponent::class.java] = TransformComponent().apply {
                    setPosition(center)
                }
                collider.components[InteractableComponent::class.java] = InteractableComponent()
                collider.components[CollisionComponent::class.java] = CollisionComponent(
                    collisionShape = listOf(
                        ShapeResource.createBox(
                            Vector3(
                                maxOf(size.x, 0.02f),
                                maxOf(size.y, 0.02f),
                                maxOf(size.z, 0.02f),
                            )
                        )
                    ),
                    physicsMaterial = PhysicsMaterialResource(),
                )
                node.addChild(collider)

                // 用基准朝向测一次"近面距离/缩放"，之后缩放与手势不再逐帧求包围盒
                val baseQ = EulerAngles(0f, yaw, 0f).toQuat()
                val forward = baseQ.rotateVector(Vector3(0f, 0f, -1f))
                val zSign = if (center.z >= 0f) -1f else 1f
                val ySign = if (model.fromStorage || model.yDown) -1f else 1f
                node.components[TransformComponent::class.java]?.apply {
                    setQuaternion(baseQ)
                    setScaleVector(Vector3(scale, scale * ySign, scale * zSign))
                    setPosition(eye)
                }
                val placed = runCatching { node.getVisualBounds(null) }.getOrNull()
                val nearUnit = placed?.let { b ->
                    val along = forward.x * (b.center.x - eye.x) +
                        forward.y * (b.center.y - eye.y) +
                        forward.z * (b.center.z - eye.z)
                    val spread = kotlin.math.abs(forward.x) * b.halfExtent.x +
                        kotlin.math.abs(forward.y) * b.halfExtent.y +
                        kotlin.math.abs(forward.z) * b.halfExtent.z
                    (along - spread) / scale
                }?.takeIf { it.isFinite() } ?: 0f

                placement = Placement(scale, center, size, scene, nearUnit)
                entity = node
                applyTransform()
                status = ""
                Log.i(
                    TAG,
                    "${model.id} mounted scale=$scale size=$size center=$center nearUnit=$nearUnit",
                )
            }

            panelEntity = attachments.entity(PANEL_ID)
            panelEntity?.let {
                content.addEntity(it)
                // 面板位置统一在 applyTransform 里计算（放在模型下方）
                applyTransform()
            }
        },
        update = { _, _ -> },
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

/** Compose 像素坐标换算成物理米（与 SDK Free 3D Drag 示例一致）。 */
private fun Float.pxToMeters(density: Density, converter: PhysicalLengthConverter): Float =
    with(density) { converter.dpToLength(toDp(), LengthUnit.Meters) }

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