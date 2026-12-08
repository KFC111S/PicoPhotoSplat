package com.jiarui.photosplat.content

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiarui.photosplat.data.AppAnchor
import com.jiarui.photosplat.data.CutRequest
import com.jiarui.photosplat.data.CutSession
import com.jiarui.photosplat.data.ModelSelection
import com.jiarui.photosplat.data.SharpClient
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatModel
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshInstancesResource
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Transform
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandTrackingProvider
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
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random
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

/** 照片 → 粒子 → 张开手展开模型的阶段（仿 PinchDrop）。 */
private enum class PickupPhase { CARD, TRANSFER, GATHER, REVEAL, DONE }

private class PickupState {
    var phase = PickupPhase.CARD
    var card: Entity? = null
    var cardBack: Entity? = null
    var cardCenter = Vector3.ZERO
    var cardHalfW = 0.15f
    var cardHalfH = 0.10f
    var cardRight = Vector3(1f, 0f, 0f)
    var cardUp = Vector3(0f, 1f, 0f)
    var cardNormal = Vector3(0f, 0f, 1f)
    var root: Entity? = null
    var particleEntities: List<Entity> = emptyList()
    var resources: List<MeshInstancesResource> = emptyList()
    var dots: List<PhotoDot> = emptyList()
    var tick = 0
    var pinchStart = 0L
    var lastHand = 0L
    var revealStart = 0L
    var revealFrom = Vector3.ZERO
    var revealPos = Vector3.ZERO
    var revealQuat: Quat = Quat.identity()
    var revealScale = Vector3(1f, 1f, 1f)
    var revealPivot = Vector3.ZERO
    var revealCenter = Vector3.ZERO
    var lastDiag = 0L
}

/** 照片上的一颗粒子：初始位置在照片平面，飞到掌心附近。 */
private class PhotoDot(
    val bucket: Int,
    val id: String,
    val start: Vector3,
    val scatter: Vector3,
    val delay: Float,
    var resIndex: Int = -1,
)

private fun distance(a: Vector3, b: Vector3): Float {
    val dx = a.x - b.x
    val dy = a.y - b.y
    val dz = a.z - b.z
    return sqrt(dx * dx + dy * dy + dz * dz)
}

private fun lerp(a: Vector3, b: Vector3, t: Float): Vector3 =
    Vector3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t)

@Composable
fun ModelStagePage(bundle: Bundle?) {
    DisposableEffect(Unit) {
        ModelSelection.stageOpen = true
        onDispose { ModelSelection.stageOpen = false }
    }

    // 已打开 Stage 时，画廊/上传窗口只更新 ModelSelection.bundle；
    // 这里原地重建模型，Stage 的空间原点保持不变。
    val activeBundle = ModelSelection.bundle ?: bundle
    val generatedPath = activeBundle?.getString("modelPath")
    val generatedThumb = generatedPath?.let { path ->
        val file = File(path)
        File(
            file.parentFile,
            file.nameWithoutExtension.removeSuffix("_cut") + ".jpg",
        ).takeIf { it.isFile }?.absolutePath
    }
    val model = if (!generatedPath.isNullOrBlank()) {
        SplatModel(
            id = "generated",
            title = activeBundle?.getString("modelTitle") ?: "我的重建",
            subtitle = "刚生成的高斯模型",
            assetPath = generatedPath,
            thumbAsset = "",
            gaussianCount = "—",
            fromStorage = true,
            thumbFile = generatedThumb,
        )
    } else {
        SplatCatalog.byId(activeBundle?.getString(SplatCatalog.KEY_MODEL_ID))
            ?: SplatCatalog.models.first()
    }

    key(ModelSelection.sessionId) {
        ModelStage(model)
    }
}

@Composable
private fun ModelStage(model: SplatModel) {
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val hmd = remember { HMDTrackingProvider() }
    val hands = remember { HandTrackingProvider() }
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
    // 照片 -> 粒子 -> 张开手展开模型（仿 PinchDrop）
    val pickup = remember(model.id) { PickupState() }
    var revealed by remember(model.id) { mutableStateOf(false) }
    var handHint by remember(model.id) {
        mutableStateOf("捏住照片，拖出来，张开手把模型放到房间里")
    }

    DisposableEffect(Unit) {
        hmd.start()
        val startResult = hands.start()
        Log.i(TAG, "hands start=$startResult support=${hands.supportState.value}")
        onDispose {
            hmd.stop()
            hands.stop()
            entity?.destroy()
            entity = null
            // 面板也是我们自己加的实体，不销毁会留在 Stage 里挡住下一个模型
            panelEntity?.destroy()
            panelEntity = null
            pickup.card?.destroy()
            pickup.card = null
            pickup.cardBack?.destroy()
            pickup.cardBack = null
            pickup.particleEntities.forEach { it.destroy() }
            pickup.particleEntities = emptyList()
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
        panelEntity?.enabled = true
    }

    fun cutJobId(): String? {
        if (!model.fromStorage) return null
        val name = File(model.assetPath).nameWithoutExtension
        return name.removeSuffix("_cut").takeIf { it.isNotBlank() }
    }

    /** 跳过手势，直接显示模型（手部追踪不可用或赶时间时用）。 */
    fun showDirectly() {
        pickup.phase = PickupPhase.DONE
        pickup.card?.enabled = false
        pickup.cardBack?.enabled = false
        pickup.particleEntities.forEach { it.enabled = false }
        entity?.enabled = true
        revealed = true
        applyTransform()
    }

    fun cancelPickup() {
        pickup.phase = PickupPhase.CARD
        pickup.card?.enabled = true
        pickup.cardBack?.enabled = true
        pickup.particleEntities.forEach { it.enabled = false }
        handHint = "捏住照片，拖出来，张开手把模型放到房间里"
    }

    /** 张开手：以当前头位重新锚定，模型从掌心长到视线前方。 */
    fun startReveal(palm: Vector3, now: Long) {
        val node = entity ?: return
        pickup.phase = PickupPhase.REVEAL
        pickup.revealStart = now
        pickup.revealFrom = palm
        val pose = hmd.latestData.hmdPose
        if (pose.position != Vector3.ZERO) {
            eye = Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z)
            yaw = pose.rotation.toEulerAngles().yaw
        }
        zoom = 1f
        userOffset = Vector3.ZERO
        userRotation = Quat.identity()
        applyTransform()
        node.components[TransformComponent::class.java]?.let {
            pickup.revealPos = it.position
            pickup.revealQuat = it.quaternion
            pickup.revealScale = it.scaleVector
        }
        pickup.particleEntities.forEach { it.enabled = false }
        // 场景的拍摄原点在用户身后，若从原点缩放会扫过相机；
        // 改成以"可视中心"为枢轴原地放大，点云不会穿过相机。
        if (placement.isScene) {
            // 以"离用户最近的那个角"为枢轴：近面固定在 1.6m，
            // 模型向远处长大，既是从小变大又不会扫过相机
            val forward = pickup.revealQuat.rotateVector(Vector3(0f, 0f, -1f))
            val fLocal = pickup.revealQuat.conjugate().rotateVector(forward)
            // 缩放带 y/z 翻转，判断近面时要把翻转算进去
            val ex = fLocal.x * pickup.revealScale.x
            val ey = fLocal.y * pickup.revealScale.y
            val ez = fLocal.z * pickup.revealScale.z
            val half = Vector3(
                placement.size.x * 0.5f,
                placement.size.y * 0.5f,
                placement.size.z * 0.5f,
            )
            val pivot = Vector3(
                (placement.center.x - if (ex >= 0f) half.x else -half.x) *
                    pickup.revealScale.x,
                (placement.center.y - if (ey >= 0f) half.y else -half.y) *
                    pickup.revealScale.y,
                (placement.center.z - if (ez >= 0f) half.z else -half.z) *
                    pickup.revealScale.z,
            )
            val rotated = pickup.revealQuat.rotateVector(pivot)
            pickup.revealPivot = pivot
            pickup.revealCenter = Vector3(
                pickup.revealPos.x + rotated.x,
                pickup.revealPos.y + rotated.y,
                pickup.revealPos.z + rotated.z,
            )
            val s0 = 0.08f
            // 第一帧把近面放在掌心，之后一边长大一边推到 1.6m 的最终位置
            val p0 = Vector3(
                palm.x - rotated.x * s0,
                palm.y - rotated.y * s0,
                palm.z - rotated.z * s0,
            )
            node.components[TransformComponent::class.java]?.apply {
                setQuaternion(pickup.revealQuat)
                setScaleVector(
                    Vector3(
                        pickup.revealScale.x * s0,
                        pickup.revealScale.y * s0,
                        pickup.revealScale.z * s0,
                    )
                )
                setPosition(p0)
            }
            node.enabled = true
            Log.i(TAG, "scene reveal center=${pickup.revealCenter}")
            return
        }
        // 先缩到掌心大小再启用，避免第一帧以最终尺寸闪一下
        node.components[TransformComponent::class.java]?.apply {
            setQuaternion(pickup.revealQuat)
            setScaleVector(
                Vector3(
                    pickup.revealScale.x * 0.027f,
                    pickup.revealScale.y * 0.027f,
                    pickup.revealScale.z * 0.027f,
                )
            )
            setPosition(palm)
        }
        node.enabled = true
        Log.i(TAG, "reveal start palm=$palm target=${pickup.revealPos}")
    }

    LaunchedEffect(model.id) {
        while (true) {
            val st = pickup
            if (st.phase != PickupPhase.DONE) {
                val now = System.currentTimeMillis()
                val data = runCatching { hands.latestData }.getOrNull()
                val hand = data?.right ?: data?.left
                val root = pickup.root
                fun local(v: Vector3?): Vector3? =
                    if (v != null && root != null) root.convertPositionFrom(v, null) else v
                val palm = local(hand?.get(HandJoint.Index.PALM)?.position)
                val thumb = hand?.get(HandJoint.Index.THUMB_TIP)?.position
                val index = hand?.get(HandJoint.Index.INDEX_TIP)?.position
                val gap = if (thumb != null && index != null) distance(thumb, index) else -1f

                if (now - st.lastDiag > 700) {
                    st.lastDiag = now
                    val d = if (palm != null) distance(palm, st.cardCenter) else -1f
                    Log.i(
                        TAG,
                        "pickup phase=${st.phase} hand=${hand != null} gap=$gap " +
                            "palm=$palm raw=${hand?.get(HandJoint.Index.PALM)?.position} " +
                            "card=${st.cardCenter} dist=$d",
                    )
                }

                when (st.phase) {
                    PickupPhase.CARD -> {
                        if (palm != null && gap >= 0f) {
                            st.lastHand = now
                            // 必须伸手碰到照片再捏合：把手掌位置换到卡片坐标系，
                            // 落在卡片外扩 12cm 的范围内、离卡片平面 22cm 以内才算
                            val dx = palm.x - st.cardCenter.x
                            val dy = palm.y - st.cardCenter.y
                            val dz = palm.z - st.cardCenter.z
                            val lx = dx * st.cardRight.x + dy * st.cardRight.y + dz * st.cardRight.z
                            val ly = dx * st.cardUp.x + dy * st.cardUp.y + dz * st.cardUp.z
                            val lz = dx * st.cardNormal.x + dy * st.cardNormal.y +
                                dz * st.cardNormal.z
                            val onCard = abs(lx) < st.cardHalfW + 0.12f &&
                                abs(ly) < st.cardHalfH + 0.12f &&
                                abs(lz) < 0.22f
                            if (gap < 0.035f && onCard) {
                                st.phase = PickupPhase.TRANSFER
                                st.pinchStart = now
                                st.card?.enabled = false
                                st.cardBack?.enabled = false
                                st.particleEntities.forEach { it.enabled = true }
                                handHint = "粒子飞向手心…"
                                Log.i(
                                    TAG,
                                    "pickup pinch gap=$gap palm=$palm dots=${st.dots.size}",
                                )
                            }
                        }
                    }

                    PickupPhase.TRANSFER, PickupPhase.GATHER -> {
                        if (palm == null) {
                            if (now - st.lastHand > 250) cancelPickup()
                        } else {
                            st.lastHand = now
                            val elapsed = (now - st.pinchStart) / 1000f
                            // 实例化粒子：隔帧更新，~1000 个点也不掉帧
                            st.tick++
                            if (st.tick % 3 == 0) {
                                // 朝头方向偏移，粒子停在手掌朝向用户的一侧，不会钻到手后面
                                val head = hmd.latestData.hmdPose.position
                                val hx = head.x - palm.x
                                val hy = head.y - palm.y
                                val hz = head.z - palm.z
                                val hl = sqrt(hx * hx + hy * hy + hz * hz).coerceAtLeast(1e-3f)
                                val nx = hx / hl * 0.045f
                                val ny = hy / hl * 0.045f
                                val nz = hz / hl * 0.045f
                                st.dots.forEach { d ->
                                    val res = st.resources.getOrNull(d.resIndex)
                                        ?: return@forEach
                                    val local = ((elapsed - d.delay) / 0.95f).coerceIn(0f, 1f)
                                    val e = 1f - (1f - local) * (1f - local)
                                    val target = Vector3(
                                        palm.x + nx + d.scatter.x * 0.6f,
                                        palm.y + ny + d.scatter.y * 0.6f,
                                        palm.z + nz + d.scatter.z * 0.6f,
                                    )
                                    res.update(
                                        d.id,
                                        Transform(
                                            lerp(d.start, target, e),
                                            EulerAngles(0f, 0f, 0f),
                                            Vector3(1f, 1f, 1f),
                                        ),
                                    )
                                }
                            }
                            if (st.phase == PickupPhase.TRANSFER && elapsed > 1.35f) {
                                st.phase = PickupPhase.GATHER
                                st.card?.enabled = false
                                st.cardBack?.enabled = false
                                handHint = "张开手，模型会出现在你面前"
                                Log.i(TAG, "pickup gathered")
                            }
                            if (gap > 0.05f && elapsed > 0.45f) {
                                startReveal(palm, now)
                            }
                        }
                    }

                    PickupPhase.REVEAL -> {
                        val t = ((now - st.revealStart) / 1000f / 1.7f).coerceIn(0f, 1f)
                        val grown = (1f - (1f + 5f * t) * kotlin.math.exp(-5f * t)) /
                            (1f - 6f * kotlin.math.exp(-5f))
                        val s0 = if (placement.isScene) 0.08f else 0.027f
                        val s = s0 + (1f - s0) * grown
                        entity?.components[TransformComponent::class.java]?.apply {
                            setQuaternion(st.revealQuat)
                            setScaleVector(
                                Vector3(
                                    st.revealScale.x * s,
                                    st.revealScale.y * s,
                                    st.revealScale.z * s,
                                )
                            )
                            if (placement.isScene) {
                                // 近面从掌心移动到最终位置，模型向远处长大，
                                // 全程不会扫过相机
                                val anchor = lerp(st.revealFrom, st.revealCenter, grown)
                                val p = Vector3(
                                    st.revealPivot.x * s,
                                    st.revealPivot.y * s,
                                    st.revealPivot.z * s,
                                )
                                val r = st.revealQuat.rotateVector(p)
                                setPosition(
                                    Vector3(
                                        anchor.x - r.x,
                                        anchor.y - r.y,
                                        anchor.z - r.z,
                                    )
                                )
                            } else {
                                setPosition(lerp(st.revealFrom, st.revealPos, grown))
                            }
                        }
                        if (t >= 1f) {
                            st.phase = PickupPhase.DONE
                            revealed = true
                            handHint = ""
                            applyTransform()
                            Log.i(TAG, "reveal done")
                        }
                    }

                    else -> {}
                }
            }
            delay(16)
        }
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(entity, revealed) {
                if (!revealed) return@pointerInput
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
                    // 按需求：模型允许拖动/缩放，但不做旋转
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
                            .pointerInput(revealed) {
                                if (!revealed) return@pointerInput
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    // 单帧位移限幅，手部追踪跳点时面板不会乱飞
                                    val dx = dragAmount.x.pxToMeters(density, converter)
                                        .coerceIn(-0.03f, 0.03f)
                                    val dy = dragAmount.y.pxToMeters(density, converter)
                                        .coerceIn(-0.03f, 0.03f)
                                    panelDragX = (panelDragX + dx).coerceIn(-0.9f, 0.9f)
                                    panelDragY = (panelDragY - dy).coerceIn(-0.7f, 0.7f)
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
                    if (revealed) {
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
                        if (model.fromStorage) {
                            Button(onClick = {
                                val id = cutJobId()
                                if (id == null) {
                                    status = "示例模型不支持裁切"
                                } else {
                                    // 切割画布放到「生成」窗口：和原图/切割结果/AI 改图在同一页
                                    CutRequest.request(id)
                                    ModelSelection.stageOpen = false
                                    scope.launch {
                                        // 退出 Stage 前恢复被最小化的画廊窗口
                                        runCatching { navigator.restoreWindowContainer() }
                                        runCatching { navigator.closeStage() }
                                        navigator.openWindowContainer(
                                            SplatCatalog.UPLOAD_CONTAINER_ID,
                                            "upload",
                                            null,
                                        )
                                    }
                                }
                            }) {
                                Text("切割", fontSize = 20.sp)
                            }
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
                            ModelSelection.stageOpen = false
                            scope.launch {
                                runCatching { navigator.restoreWindowContainer() }
                                navigator.closeStage()
                            }
                        }) {
                            Text("退出", fontSize = 20.sp)
                        }
                    }
                    Text(
                        "模型可拖动/双手缩放，不可旋转 · 拖动手柄移动面板",
                        fontSize = 18.sp,
                        color = Color(0x99FFFFFF),
                    )
                    } else {
                        Text(handHint, fontSize = 22.sp, color = Color(0xFFFFE0A3))
                        Text(
                            "捏住照片后手不要松开；粒子到手心后张开手",
                            fontSize = 18.sp,
                            color = Color(0x99FFFFFF),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = { showDirectly() }) {
                                Text("直接显示", fontSize = 20.sp)
                            }
                            Button(onClick = {
                                ModelSelection.stageOpen = false
                                scope.launch {
                                    runCatching { navigator.restoreWindowContainer() }
                                    navigator.closeStage()
                                }
                            }) {
                                Text("退出", fontSize = 20.sp)
                            }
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

            val thumb = withContext(Dispatchers.IO) { loadThumbBitmap(context, model) }

            loaded.onSuccess { resource ->
                val node = Entity()
                val splat = GaussianSplattingComponent()
                splat.gaussianSplattingResource = resource
                // 性能模式在相机/模型快速移动时会有画面差异（闪烁），关掉用标准渲染
                splat.enablePerformanceMode = false
                node.components[GaussianSplattingComponent::class.java] = splat
                content.addEntity(node)

                // Stage 的原点/朝向是"打开 Stage 那一刻"的头位；用户转头后再打开，
                // 照片和模型会跟着新朝向走。这里换算回应用刚启动时的头位，
                // 保证每次都在应用一开始的位置出现。
                // Stage 刚打开时 HMD 位姿可能还是 0，等一下再换算
                var stagePose = hmd.latestData.hmdPose
                var waited = 0
                while (stagePose.position == Vector3.ZERO && waited < 40) {
                    delay(50)
                    stagePose = hmd.latestData.hmdPose
                    waited++
                }
                val anchorPos = AppAnchor.position
                val anchorYaw = AppAnchor.yaw
                if (anchorPos != null && anchorYaw != null && stagePose.position != Vector3.ZERO) {
                    val stageYaw = stagePose.rotation.toEulerAngles().yaw
                    val dx = anchorPos.x - stagePose.position.x
                    val dz = anchorPos.z - stagePose.position.z
                    val c = kotlin.math.cos(-stageYaw)
                    val s = kotlin.math.sin(-stageYaw)
                    eye = Vector3(dx * c - dz * s, 1.1f, dx * s + dz * c)
                    yaw = anchorYaw - stageYaw
                } else {
                    eye = Vector3(0f, 1.1f, 0f)
                    yaw = 0f
                }
                Log.i(TAG, "${model.id} anchor eye=$eye yaw=$yaw stage=${stagePose.position}")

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
                // 先不显示模型：等用户捏住照片、张开手后再展开
                node.enabled = revealed
                status = ""
                Log.i(
                    TAG,
                    "${model.id} mounted scale=$scale size=$size center=$center nearUnit=$nearUnit",
                )

                // 手部关节是全局坐标，转成 SpatialView 内容坐标再用
                if (pickup.root == null) {
                    val root = Entity()
                    content.addEntity(root)
                    pickup.root = root
                }

                if (thumb == null) {
                    // 没有缩略图（老模型/示例缺图）时退回直接显示
                    node.enabled = true
                    pickup.phase = PickupPhase.DONE
                    revealed = true
                    applyTransform()
                }

                if (thumb != null && pickup.card == null) {
                    val aspect = thumb.width.toFloat() / maxOf(1, thumb.height)
                    val cardH = 0.30f
                    val cardW = (cardH * aspect).coerceIn(0.12f, 0.52f)
                    val texture = TextureResource.create(thumb)
                    val material = UnlitMaterial.create().apply {
                        setBaseColorTexture(texture)
                        // 照片卡片可能从两面看，关闭背面剔除
                        setCullingMode(MaterialCullingMode.NONE)
                    }
                    val card = ModelEntity(MeshResource.createPlane(cardW, cardH), material)
                    // 放在坐姿也够得到的位置：胸口高度、前方 0.7m
                    val cardPos = Vector3(eye.x, eye.y - 0.15f, eye.z - 0.7f)
                    card.components[TransformComponent::class.java]?.apply {
                        setPosition(cardPos)
                        setQuaternion(EulerAngles(0f, yaw, 0f).toQuat())
                    }
                    // 白色底板：贴图异常时也能看到卡片位置
                    val backMat = UnlitMaterial.create().apply {
                        setBaseColor(Color4(0.92f, 0.92f, 0.95f, 1f))
                    }
                    val back = ModelEntity(
                        MeshResource.createPlane(cardW + 0.03f, cardH + 0.03f),
                        backMat,
                    )
                    back.components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(cardPos.x, cardPos.y, cardPos.z - 0.005f))
                        setQuaternion(EulerAngles(0f, yaw, 0f).toQuat())
                    }
                    content.addEntity(back)
                    content.addEntity(card)
                    pickup.card = card
                    pickup.cardBack = back
                    pickup.cardCenter = cardPos
                    pickup.cardHalfW = cardW * 0.5f
                    pickup.cardHalfH = cardH * 0.5f
                    val cardQ = EulerAngles(0f, yaw, 0f).toQuat()
                    pickup.cardRight = cardQ.rotateVector(Vector3(1f, 0f, 0f))
                    pickup.cardUp = cardQ.rotateVector(Vector3(0f, 1f, 0f))
                    pickup.cardNormal = cardQ.rotateVector(Vector3(0f, 0f, 1f))
                    val cb = runCatching { card.getVisualBounds(null) }.getOrNull()
                    Log.i(
                        TAG,
                        "card bounds center=${cb?.center} half=${cb?.halfExtent} " +
                            "pos=$cardPos size=${cardW}x${cardH}",
                    )

                    // 照片按网格采样成 ~1000 个像素点，按颜色分桶后用实例化网格渲染
                    val imgAspect = thumb.width.toFloat() / maxOf(1, thumb.height)
                    val rows = sqrt(420f / imgAspect).roundToInt().coerceIn(12, 28)
                    val cols = (rows * imgAspect).roundToInt().coerceIn(16, 64)
                    val q = EulerAngles(0f, yaw, 0f).toQuat()
                    val right = q.rotateVector(Vector3(1f, 0f, 0f))
                    val up = q.rotateVector(Vector3(0f, 1f, 0f))
                    val halfW = pickup.cardHalfW
                    val halfH = pickup.cardHalfH
                    val sums = FloatArray(27 * 3)
                    val counts = IntArray(27)
                    val dots = ArrayList<PhotoDot>(rows * cols)
                    for (row in 0 until rows) {
                        for (col in 0 until cols) {
                            val u = (col + 0.5f) / cols
                            val v = (row + 0.5f) / rows
                            val px = (u * (thumb.width - 1)).toInt()
                            val py = (v * (thumb.height - 1)).toInt()
                            val c = thumb.getPixel(px, py)
                            val rf = android.graphics.Color.red(c) / 255f
                            val gf = android.graphics.Color.green(c) / 255f
                            val bf = android.graphics.Color.blue(c) / 255f
                            val bucket = (rf * 2.999f).toInt() * 9 +
                                (gf * 2.999f).toInt() * 3 +
                                (bf * 2.999f).toInt()
                            sums[bucket * 3] += rf
                            sums[bucket * 3 + 1] += gf
                            sums[bucket * 3 + 2] += bf
                            counts[bucket]++
                            val lx = (u - 0.5f) * 2f
                            val ly = (0.5f - v) * 2f
                            val start = Vector3(
                                cardPos.x + right.x * lx * halfW + up.x * ly * halfH,
                                cardPos.y + right.y * lx * halfW + up.y * ly * halfH,
                                cardPos.z + right.z * lx * halfW + up.z * ly * halfH,
                            )
                            dots += PhotoDot(
                                bucket = bucket,
                                id = "p${dots.size}",
                                start = start,
                                scatter = Vector3(
                                    Random.nextFloat() * 0.05f - 0.025f,
                                    Random.nextFloat() * 0.05f - 0.025f,
                                    Random.nextFloat() * 0.05f - 0.025f,
                                ),
                                delay = Random.nextFloat() * 0.35f,
                            )
                        }
                    }
                    // 用小方块当像素点：2.4mm，三角形数远少于球体，1000 个也不卡
                    val dotMesh = MeshResource.createBox(Vector3(0.0024f))
                    val resources = ArrayList<MeshInstancesResource>()
                    val entities = ArrayList<Entity>()
                    for (b in 0 until 27) {
                        if (counts[b] == 0) continue
                        val resIndex = resources.size
                        val members = dots.filter { it.bucket == b }
                        members.forEach { it.resIndex = resIndex }
                        val list = members.map {
                            MeshInstancesResource.Instance(
                                it.id,
                                Transform(
                                    it.start,
                                    EulerAngles(0f, 0f, 0f),
                                    Vector3(1f, 1f, 1f),
                                ),
                            )
                        }
                        val res = MeshInstancesResource.create("dots$b", list)
                        val n = counts[b].toFloat()
                        val mat = UnlitMaterial.create().apply {
                            setBaseColor(
                                Color4(
                                    0.25f + 0.75f * sums[b * 3] / n,
                                    0.25f + 0.75f * sums[b * 3 + 1] / n,
                                    0.25f + 0.75f * sums[b * 3 + 2] / n,
                                    1f,
                                )
                            )
                        }
                        val e = ModelEntity(dotMesh, mat)
                        e.components[ModelComponent::class.java]!!.meshInstances = res
                        e.enabled = false
                        content.addEntity(e)
                        resources += res
                        entities += e
                    }
                    pickup.resources = resources
                    pickup.particleEntities = entities
                    pickup.dots = dots
                    Log.i(TAG, "${model.id} pickup card ready ${thumb.width}x${thumb.height} dots=${dots.size}")
                }
            }

            panelEntity = attachments.entity(PANEL_ID)
            panelEntity?.let { content.addEntity(it) }

            // 两个面板的位置/朝向/启用状态统一在 applyTransform 里计算
            applyTransform()
        },
        update = { _, _ -> },
    )
}


/** 读取模型缩略图作为拾取用的照片卡片（本地生成模型用 jpg，内置模型用 assets）。 */
private fun loadThumbBitmap(context: android.content.Context, model: SplatModel): Bitmap? {
    val file = model.thumbFile
    if (file != null) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
        return BitmapFactory.decodeFile(
            file,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }
    if (model.thumbAsset.isBlank()) return null
    return runCatching {
        context.assets.open(model.thumbAsset).use { BitmapFactory.decodeStream(it) }
    }.getOrNull()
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
        val pose = provider.latestData.hmdPose
        if (pose.position != Vector3.ZERO) return HeadPose(pose.position, pose.rotation)
        delay(50)
    }
    return null
}