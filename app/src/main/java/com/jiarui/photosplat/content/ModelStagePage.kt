package com.jiarui.photosplat.content

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.jiarui.photosplat.data.AppAnchor
import com.jiarui.photosplat.data.CutRequest
import com.jiarui.photosplat.data.DebugFlags
import com.jiarui.photosplat.data.ModelSelection
import com.jiarui.photosplat.data.SplatCatalog
import com.jiarui.photosplat.data.SplatModel
import com.jiarui.photosplat.platform.exitToSharedSpace
import com.jiarui.photosplat.stage.HeadPose
import com.jiarui.photosplat.stage.Placement
import com.jiarui.photosplat.stage.SCENE_MIN_DISTANCE
import com.jiarui.photosplat.stage.TARGET_DISTANCE
import com.jiarui.photosplat.stage.awaitHeadPose
import com.jiarui.photosplat.stage.distance
import com.jiarui.photosplat.stage.isScene
import com.jiarui.photosplat.stage.lerp
import com.jiarui.photosplat.stage.offsetFor
import com.jiarui.photosplat.stage.pxToMeters
import com.jiarui.photosplat.stage.revealProgress
import com.jiarui.photosplat.stage.scaleFor
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.ecs.resource.MeshInstancesResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Transform
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTransformGesture
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PhotoSplat"
private const val PANEL_ID = "model_panel"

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
    // 拖动面板的目标位置：实际位置在循环里平滑跟随，避免面板移动导致指针坐标反馈抖动
    var panelTargetX by remember(model.id) { mutableFloatStateOf(0f) }
    var panelTargetY by remember(model.id) { mutableFloatStateOf(0f) }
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

        // 面板放在视线前方、略低于眼睛。
        // 注意：面板底部不能压到视野最下方，那里是 PICO 系统底栏，
        // 点击会被系统当成 home/关闭手势，导致 app 直接退回桌面（踩过坑）。
        panelEntity?.components[TransformComponent::class.java]?.apply {
            setQuaternion(baseQ)
            setPosition(
                Vector3(
                    eye.x + forward.x * 1.1f + right.x * panelDragX + up.x * panelDragY,
                    eye.y - 0.28f + right.y * panelDragX + up.y * panelDragY,
                    eye.z + forward.z * 1.1f + right.z * panelDragX + up.z * panelDragY,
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
                        // 调试模式：自动走一遍"捏合 → 粒子 → 展开"，方便测帧率
                        if (DebugFlags.autoPickup && st.particleEntities.isNotEmpty()) {
                            st.phase = PickupPhase.TRANSFER
                            st.pinchStart = now
                            st.card?.enabled = false
                            st.cardBack?.enabled = false
                            st.particleEntities.forEach { it.enabled = true }
                            handHint = "粒子飞向手心…"
                            Log.i(TAG, "auto pickup start dots=${st.dots.size}")
                        } else if (palm != null && gap >= 0f) {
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
                            val onCard = abs(lx) < st.cardHalfW + 0.05f &&
                                abs(ly) < st.cardHalfH + 0.05f &&
                                lz > -0.08f && lz < 0.15f
                            // 手碰到照片再捏合就触发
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
                        // 调试模式没有真手，用眼前一个合成点当掌心
                        val autoPalm = if (DebugFlags.autoPickup) {
                            Vector3(eye.x, eye.y - 0.15f, eye.z - 0.45f)
                        } else {
                            null
                        }
                        val usePalm = palm ?: autoPalm
                        if (usePalm == null) {
                            if (now - st.lastHand > 250) cancelPickup()
                        } else {
                            st.lastHand = now
                            val elapsed = (now - st.pinchStart) / 1000f
                            // 实例化粒子：隔几帧更新一次，避免每帧 200+ 次 JNI 调用掉帧
                            st.tick++
                            val stride = if (st.phase == PickupPhase.GATHER) 6 else 4
                            if (st.tick % stride == 0) {
                                // 朝头方向偏移，粒子停在手掌朝向用户的一侧，不会钻到手后面
                                val head = hmd.latestData.hmdPose.position
                                val hx = head.x - usePalm.x
                                val hy = head.y - usePalm.y
                                val hz = head.z - usePalm.z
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
                                        usePalm.x + nx + d.scatter.x * 0.6f,
                                        usePalm.y + ny + d.scatter.y * 0.6f,
                                        usePalm.z + nz + d.scatter.z * 0.6f,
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
                            if (DebugFlags.autoPickup && st.phase == PickupPhase.GATHER) {
                                startReveal(usePalm, now)
                            } else if (gap > 0.05f && elapsed > 0.45f) {
                                startReveal(usePalm, now)
                            }
                        }
                    }

                    PickupPhase.REVEAL -> {
                        val t = ((now - st.revealStart) / 1000f / 1.7f).coerceIn(0f, 1f)
                        val grown = revealProgress(t)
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
            // 面板平滑跟随拖动目标，阻尼掉指针坐标反馈造成的左右抖动
            val pdx = panelTargetX - panelDragX
            val pdy = panelTargetY - panelDragY
            if (abs(pdx) > 0.0005f || abs(pdy) > 0.0005f) {
                panelDragX += pdx * 0.25f
                panelDragY += pdy * 0.25f
                applyTransform()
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
                StagePanel(
                    title = model.title,
                    subtitle = model.subtitle,
                    gaussianCount = model.gaussianCount,
                    revealed = revealed,
                    handHint = handHint,
                    status = status,
                    canCut = model.fromStorage,
                    onZoomIn = {
                        zoom = (zoom * 1.25f).coerceAtMost(2.5f)
                        applyTransform()
                    },
                    onZoomOut = {
                        zoom = (zoom / 1.25f).coerceAtLeast(0.2f)
                        applyTransform()
                    },
                    onReset = {
                        zoom = 1f
                        userOffset = Vector3.ZERO
                        userRotation = Quat.identity()
                        panelDragX = 0f
                        panelDragY = 0f
                        panelTargetX = 0f
                        panelTargetY = 0f
                        applyTransform()
                    },
                    onCut = {
                        val id = cutJobId()
                        if (id == null) {
                            status = "示例模型不支持裁切"
                        } else {
                            CutRequest.request(id)
                            ModelSelection.stageOpen = false
                            scope.launch {
                                // 先退回共享空间，再开「生成」窗口
                                navigator.exitToSharedSpace(context)
                                navigator.openWindowContainer(
                                    SplatCatalog.UPLOAD_CONTAINER_ID,
                                    "upload",
                                    null,
                                )
                            }
                        }
                    },
                    onRecenter = {
                        scope.launch {
                            val pose = awaitHeadPose {
                                val p = hmd.latestData.hmdPose
                                if (p.position != Vector3.ZERO) {
                                    HeadPose(p.position, p.rotation)
                                } else {
                                    null
                                }
                            } ?: return@launch
                            eye = Vector3(pose.position.x, pose.position.y - 0.3f, pose.position.z)
                            yaw = pose.rotation.toEulerAngles().yaw
                            zoom = 1f
                            userOffset = Vector3.ZERO
                            userRotation = Quat.identity()
                            panelDragX = 0f
                            panelDragY = 0f
                            panelTargetX = 0f
                            panelTargetY = 0f
                            applyTransform()
                            Log.i(TAG, "recenter eye=$eye yaw=$yaw")
                        }
                    },
                    onExit = {
                        ModelSelection.stageOpen = false
                        // 看完模型必须回到共享空间，否则 PICO 系统 UI 一直是隐藏的
                        scope.launch { navigator.exitToSharedSpace(context) }
                    },
                    onShowDirectly = { showDirectly() },
                    onPanelDrag = { dx, dy ->
                        panelTargetX = (panelTargetX + dx).coerceIn(-0.9f, 0.9f)
                        // 往下最多 0.3m：再低会压到 PICO 系统底栏，
                        // 点击面板会被系统当成 home/关闭手势，app 直接回桌面
                        panelTargetY = (panelTargetY + dy).coerceIn(-0.3f, 0.7f)
                    },
                )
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
                // 默认窗口就在应用启动位置（用户前方约 1.75m）。
                // 把窗口中心从窗口坐标空间换算到 Stage 坐标空间，
                // 沿窗口法线往用户方向退 1.75m 就是应用启动时的站位。
                val windowRoot = AppAnchor.windowRoot
                val stageRoot = pickup.root ?: Entity().also {
                    content.addEntity(it)
                    pickup.root = it
                }
                var anchored = false
                if (windowRoot != null) {
                    runCatching {
                        val winPos = stageRoot.convertPositionFrom(Vector3.ZERO, windowRoot)
                        val winQ = stageRoot.convertRotationFrom(Quat.identity(), windowRoot)
                        // 用"从用户指向窗口"的水平方向作为应用启动朝向，
                        // 照片/模型放在这个方向上，不再做 1.75m 后退（窗口距离不一定准）
                        val len = sqrt(winPos.x * winPos.x + winPos.z * winPos.z)
                        if (len > 0.05f) {
                            val dx = winPos.x / len
                            val dz = winPos.z / len
                            eye = Vector3(0f, 1.1f, 0f)
                            // baseQ.forward = (0,0,-1)，让它转到 (dx,0,dz)
                            yaw = kotlin.math.atan2(-dx, -dz)
                            anchored = true
                            Log.i(
                                TAG,
                                "anchor from window win=$winPos dir=($dx,$dz) yaw=$yaw",
                            )
                        }
                    }.onFailure {
                        Log.w(TAG, "window anchor failed: ${it.message}")
                    }
                }
                if (!anchored) {
                    eye = Vector3(0f, 1.1f, 0f)
                    yaw = 0f
                }
                Log.i(TAG, "${model.id} anchor eye=$eye yaw=$yaw")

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
                    // 照片放在当前 yaw 的前方 0.7m（不能直接用世界 -Z）
                    val cardForward = EulerAngles(0f, yaw, 0f).toQuat()
                        .rotateVector(Vector3(0f, 0f, -1f))
                    val cardPos = Vector3(
                        eye.x + cardForward.x * 0.7f,
                        eye.y - 0.15f,
                        eye.z + cardForward.z * 0.7f,
                    )
                    val assets = createPickupAssets(thumb, cardPos, yaw)
                    content.addEntity(assets.cardBack)
                    content.addEntity(assets.card)
                    assets.particles.forEach { content.addEntity(it) }
                    pickup.card = assets.card
                    pickup.cardBack = assets.cardBack
                    pickup.particleEntities = assets.particles
                    pickup.resources = assets.resources
                    pickup.dots = assets.dots
                    pickup.cardCenter = assets.cardCenter
                    pickup.cardHalfW = assets.cardHalfW
                    pickup.cardHalfH = assets.cardHalfH
                    pickup.cardRight = assets.cardRight
                    pickup.cardUp = assets.cardUp
                    pickup.cardNormal = assets.cardNormal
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

