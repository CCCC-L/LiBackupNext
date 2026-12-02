package com.cc.libackupnext.ui.dialog

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.cc.libackupnext.service.profile.ProfileError
import com.cc.libackupnext.service.profile.ProfileFiles
import com.cc.libackupnext.service.profile.ProfileRead
import com.cc.libackupnext.data.json.ProfileDto
import com.cc.libackupnext.ui.component.AppDialogTitleStyle
import com.cc.libackupnext.ui.component.AppSurfaceDialog
import com.cc.libackupnext.ui.component.LoadingRow
import com.cc.libackupnext.ui.di.LocalProfileTransfer
import com.cc.libackupnext.ui.di.LocalViewPrefs
import com.cc.libackupnext.ui.form.PasswordField
import com.cc.libackupnext.ui.theme.ThemeSettings
import com.cc.libackupnext.util.AppLog
import kotlinx.coroutines.launch

/** 配置弹窗的两种用途。 */
enum class ProfileMode { EXPORT, IMPORT }

/**
 * 导出 / 恢复配置的弹窗。
 */
@Composable
fun ProfileTransferDialog(
    mode: ProfileMode,
    /** 恢复时已经选好的文件；导出时为 null。 */
    fileUri: Uri? = null,
    onDismiss: () -> Unit,
    /** 写入成功、关窗之前回调：引导页拿它把仓库回填到表单。 */
    onImported: (ProfileDto) -> Unit = {},
    /** 成功后的收尾：关弹窗 + 刷新列表。 */
    onFinished: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val transfer = LocalProfileTransfer.current
    val viewPrefs = LocalViewPrefs.current

    // 打开系统保存选择器时先把自己收起来，回来再显示（同 RepoSetupDialog 的 pickFolder）
    var visible by remember { mutableStateOf(true) }
    var password by remember(mode) { mutableStateOf("") }
    var confirmPassword by remember(mode) { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val isExport = mode == ProfileMode.EXPORT

    val createDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ProfileFiles.MIME_TYPE)
    ) { uri ->
        visible = true
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            working = true
            error = null
            val result = transfer.export(uri, password.toCharArray())
            working = false
            result
                .onSuccess { onFinished() }
                .onFailure { error = it.message ?: "未知错误" }
        }
    }

    /**
     * 两次密码不一致的提示。
     * 只在「确认框已经输到和密码一样长」时才提示
     */
    val mismatch = isExport &&
            password.isNotEmpty() &&
            confirmPassword.length >= password.length &&
            password != confirmPassword

    // 状态行：进度和错误共用同一行，两者不会同时出现
    val statusText = when {
        working -> if (isExport) "正在导出…" else "正在解密…"
        mismatch -> "两次输入的密码不一致"
        else -> error
    }

    fun start() {
        if (working) return
        if (isExport) {
            visible = false
            createDocument.launch(ProfileFiles.suggestedFileName())
            return
        }

        val uri = fileUri ?: return
        scope.launch {
            working = true
            error = null
            val read = transfer.read(uri, password.toCharArray())
            if (read is ProfileRead.Ok) {
                val applied = transfer.apply(read.profile)
                working = false
                if (applied.isFailure) {
                    error = applied.exceptionOrNull()?.message ?: "写入失败"
                    return@launch
                }
                // 写完 prefs 不会自己通知任何人，主题要重新装一次才生效
                ThemeSettings.install(viewPrefs)
                AppLog.setVerbose(viewPrefs.verboseLog)
                onImported(read.profile)
                onFinished()
            } else {
                working = false
                // 密码留在框里：错了改一个字再点一次就行，不用从头敲
                error = (read as ProfileRead.Failed).error.message()
            }
        }
    }

    val canSubmit = !working && when {
        isExport -> password.isNotBlank() && password == confirmPassword
        else -> fileUri != null && password.isNotBlank()
    }

    if (!visible) return

    /**
     * 状态行：进度和错误共用同一格，高度固定 24dp（正好一行字）。
     */
    val statusHeight = 24.dp

    AppSurfaceDialog(
        onDismissRequest = { if (!working) onDismiss() },
        modifier = Modifier
            .fillMaxWidth()
            .imePadding(),
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        ),
        contentPadding = PaddingValues(vertical = 20.dp)
    ) {
        Text(
            text = if (isExport) "导出配置" else "恢复配置",
            style = AppDialogTitleStyle,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
        )

        Text(
            text = if (isExport) {
                "文件会用这个密码加密，里面包含仓库密码。"
            } else {
                "将覆盖当前的标签、黑名单、设置和仓库清单，且无法恢复。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 高度贴着内容；weight 只在屏幕太矮（键盘顶上来）时才生效，让它内部滚动
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp)
        ) {
            if (isExport) {
                PasswordField(
                    value = password,
                    onValueChange = {
                        password = it
                        error = null
                    },
                    label = "密码",
                    enabled = !working
                )
                Spacer(modifier = Modifier.height(8.dp))
                PasswordField(
                    value = confirmPassword,
                    onValueChange = {
                        confirmPassword = it
                        error = null
                    },
                    label = "再输一次",
                    enabled = !working
                )
            } else {
                PasswordField(
                    value = password,
                    onValueChange = {
                        password = it
                        error = null
                    },
                    label = "配置文件密码",
                    enabled = !working
                )
            }
        }

        // 进度 / 错误 / 校验提示都落在这固定的一格：谁也不挤谁，弹窗也不跟着跳
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(statusHeight)
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            when {
                working -> LoadingRow(indicatorSize = 16.dp, spacing = 8.dp) {
                    Text(
                        text = statusText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                statusText != null -> Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss, enabled = !working) { Text("取消") }
            TextButton(onClick = { start() }, enabled = canSubmit) {
                Text(if (isExport) "导出" else "恢复")
            }
        }
    }
}

private fun ProfileError.message(): String = when (this) {
    ProfileError.NOT_PROFILE -> "这不是 LiBackupNext 的配置文件"
    ProfileError.INCOMPLETE -> "配置文件不完整或已损坏"
    ProfileError.TOO_NEW -> "文件来自更新版本，请先升级应用"
    ProfileError.WRONG_PASSWORD -> "密码错误"
    ProfileError.UNREADABLE -> "无法读取该文件"
}
