package com.jiarui.photosplat.content

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingProvider
import kotlinx.coroutines.delay

private const val TAG = "PhotoSplat"

/** OK 手势判定阈值（实测：OK 时 gap≈0.005、index/middle≈0.65；放松时 gap≈0.04、index/middle≈1.0）。 */
private const val OK_GAP_RATIO = 0.28f
private const val OK_RELEASE_GAP_RATIO = 0.34f
private const val OK_CURL_RATIO = 0.85f
private const val OK_RELEASE_CURL_RATIO = 0.95f

/**
 * 中指伸展比：OK 时中指伸直、明显比食指长（实测 mid/idx ≈ 1.5）；
 * 普通捏合时食指也往拇指收，mid/idx ≈ 1.0~1.15。
 * 用这个比值把「捏合」和「OK」区分开。
 */
private const val OK_MIDDLE_EXTEND_RATIO = 1.25f
private const val OK_HOLD_MS = 180L
private const val OK_RELEASE_MS = 300L

/** 手短暂丢失（抖动/遮挡）时保留判定进度的宽限时间（毫秒）。 */
private const val HAND_GRACE_MS = 350L

/**
 * 监听 OK 手势（拇指食指贴合 + 食指弯曲），每次手势只回调一次，
 * 必须张开手重新上膛后才能再次触发。
 *
 * 注意：手部追踪只在 Full Space（Stage 已打开）有数据。
 */
@Composable
fun OkGestureDetector(onTrigger: () -> Unit) {
    val hands = remember { HandTrackingProvider() }
    val currentTrigger by rememberUpdatedState(onTrigger)

    DisposableEffect(Unit) {
        hands.start()
        onDispose { hands.stop() }
    }

    LaunchedEffect(Unit) {
        var closedSince = 0L
        var openSince = 0L
        var armed = true
        var lastLoggedState = -1
        var lastSeen = 0L
        var lastLog = 0L

        while (true) {
            val state = hands.supportState.value
            if (state != lastLoggedState) {
                lastLoggedState = state
                Log.i(TAG, "hand supportState=$state providerState=${hands.state}")
            }

            val now = System.currentTimeMillis()
            val data = hands.latestData
            // 右手有数据不代表它被追踪（可能是零帧），两只手都要判定。
            val tracked = listOfNotNull(data.right, data.left).filter { it.isTracked() }
            if (tracked.isEmpty()) {
                // 手短暂丢失时不要立刻清零，否则计时反复重启导致"很难触发"。
                if (now - lastSeen > HAND_GRACE_MS) {
                    closedSince = 0L
                    openSince = 0L
                }
            } else {
                lastSeen = now

                var isOk = false
                var released = true
                var gap = 0f
                var palm = 0f
                var indexReach = 0f
                var middleReach = 0f
                var ringReach = 0f
                var littleReach = 0f
                tracked.forEach { hand ->
                    val wrist = hand[HandJoint.Index.WRIST].position
                    val g = (hand[HandJoint.Index.THUMB_TIP].position - hand[HandJoint.Index.INDEX_TIP].position).length()
                    val p = (hand[HandJoint.Index.MIDDLE_PROXIMAL].position - wrist).length()
                    val idx = (hand[HandJoint.Index.INDEX_TIP].position - wrist).length()
                    val mid = (hand[HandJoint.Index.MIDDLE_TIP].position - wrist).length()
                    val ring = (hand[HandJoint.Index.RING_TIP].position - wrist).length()
                    val little = (hand[HandJoint.Index.LITTLE_TIP].position - wrist).length()
                    ringReach = ring
                    littleReach = little
                    val middleExtended = mid > OK_MIDDLE_EXTEND_RATIO * idx
                    if (g < OK_GAP_RATIO * p && idx < OK_CURL_RATIO * mid && middleExtended) {
                        isOk = true
                        gap = g
                        palm = p
                        indexReach = idx
                        middleReach = mid
                    }
                    released = released && (g > OK_RELEASE_GAP_RATIO * p || idx > OK_RELEASE_CURL_RATIO * mid)
                }

                if (now - lastLog > 500) {
                    lastLog = now
                    Log.i(
                        TAG,
                        "hands=${tracked.size} gap=${"%.3f".format(gap)} " +
                            "idx=${"%.3f".format(indexReach)} mid=${"%.3f".format(middleReach)} " +
                            "ring=${"%.3f".format(ringReach)} little=${"%.3f".format(littleReach)} " +
                            "ok=$isOk rel=$released armed=$armed held=${now - closedSince}ms",
                    )
                }

                when {
                    isOk -> {
                        openSince = 0L
                        if (armed) {
                            if (closedSince == 0L) closedSince = now
                            if (now - closedSince >= OK_HOLD_MS) {
                                armed = false
                                closedSince = 0L
                                currentTrigger()
                            }
                        }
                    }
                    released -> {
                        closedSince = 0L
                        if (!armed) {
                            if (openSince == 0L) openSince = now
                            if (now - openSince >= OK_RELEASE_MS) {
                                armed = true
                                openSince = 0L
                                Log.i(TAG, "ok gesture re-armed")
                            }
                        }
                    }
                    else -> {
                        closedSince = 0L
                        openSince = 0L
                    }
                }
            }
            delay(30)
        }
    }
}

/** 手未被追踪时所有关节都在原点，用"手腕到中指根有实际跨度"确认手在视野里。 */
private fun HandPose.isTracked(): Boolean {
    val wrist = this[HandJoint.Index.WRIST].position
    val middleBase = this[HandJoint.Index.MIDDLE_PROXIMAL].position
    val middleTip = this[HandJoint.Index.MIDDLE_TIP].position
    if (wrist.length() < 1e-3f) return false
    // 关节塌缩（全在手腕处）时说明只是占位数据，不是真的追踪到
    if ((middleBase - wrist).length() < 0.03f) return false
    if ((middleTip - wrist).length() < 0.03f) return false
    return true
}
