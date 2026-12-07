package com.cc.libackupnext.ui.component

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.cc.libackupnext.util.AppLog

/**
 * 双击确认守卫：同一个动作在 [windowMillis] 内点两次才算确认。
 *
 * 第一次点击只提示 [onFirstClick]，不执行操作，避免误触删除 / 覆盖这类危险按钮。
 */
class DoubleClickGuard(
    private val windowMillis: Long = 300L,
    private val onFirstClick: () -> Unit = {}
) {
    private var pendingAction: String? = null
    private var pendingAt = 0L

    /** 返回 true 表示构成双击，可以执行操作。 */
    fun consume(action: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        return if (pendingAction == action && now - pendingAt < windowMillis) {
            pendingAction = null
            true
        } else {
            pendingAction = action
            pendingAt = now
            onFirstClick()
            false
        }
    }

    /** 取消待确认状态（例如弹窗关闭时）。 */
    fun reset() {
        pendingAction = null
    }
}

@Composable
fun rememberDoubleClickGuard(hint: String = "双击执行"): DoubleClickGuard =
    remember(hint) {
        // 全应用共用的 Toast：新提示会替换上一条，不会一条条排队
        DoubleClickGuard { AppLog.toastOnMain(hint) }
    }
