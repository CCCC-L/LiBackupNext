package com.cc.libackupnext.service.root

import android.os.IBinder
import com.cc.libackupnext.util.AppLog

/**
 * 把设置页的「详细日志」开关推给 :root 服务，同一 binder、同一取值只推一次。
 *
 * :root 进程不读 AppPrefs，开关只能由主进程显式推；root 被杀重启后 binder 换新，
 * 下次 [sync] 自动重推。推送失败不记状态，留给下次重试。
 */
internal class VerboseSync<S>(
    private val binderOf: (S) -> IBinder,
    private val push: (S, Boolean) -> Unit,
) {
    private var binder: IBinder? = null
    private var sent = false

    /** 每次拿到服务后调用；无变化时只是一次引用比较。 */
    @Synchronized
    fun sync(service: S) {
        val enabled = AppLog.isVerbose()
        val current = binderOf(service)
        if (binder === current && sent == enabled) return
        runCatching { push(service, enabled) }
            .onSuccess {
                binder = current
                sent = enabled
            }
    }
}
