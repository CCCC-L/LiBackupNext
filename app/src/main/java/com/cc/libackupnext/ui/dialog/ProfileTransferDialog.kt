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

/** 配置弹窗的两种用途：标题、确认按钮文案和进行中文案。 */
enum class ProfileMode(
    val title: String,
    val confirmLabel: String,
    val workingText: String
) {
    EXPORT("导出配置", "导出", "正在导出…"),
    IMPORT("恢复配置", "恢复", "正在读取…")
}

/**
 * 导出 / 恢复配置的弹窗。
 */
@Composable
fun ProfileTransferDialog(
    mode: ProfileMode,
    /** 恢复时已经选好的文件；导出时为 null。 */
    fileUri: Uri? = null,
    onDismiss: () -> Unit,
    /** 导出成功后的收尾：只关弹窗（导出没改任何设置，不该触发列表重载）。纯导入调用方可省略。 */
    onExported: () -> Unit = {},
    /** 恢复写入成功、关窗之前回调：引导页拿它把仓库回填到表单。 */
    onImported: (ProfileDto) -> Unit = {},
    /** 恢复成功后的收尾：关弹窗 + 刷新列表。 */
    onRestored: () -> Unit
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
                .onSuccess { onExported() }
                .onFailure { error = it.message ?: "未知错误" }
        }
    }

    // 确认框输到和密码一样长仍不一致才提示，免得刚敲第一个字就报错
    val mismatch = isExport &&
            password.isNotEmpty() &&
            confirmPassword.length >= password.length &&
            password != confirmPassword

    // 状态行：进度、校验提示和错误共用同一格，不会同时出现
    val statusText = when {
        working -> mode.workingText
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
                onRestored()
            } else {
                working = false
                // 密码留在框里：错了改一个字再点一次就行，不用从头敲
                error = (read as ProfileRead.Failed).error.message
            }
        }
    }

    val canSubmit = !working && when {
        // 密码和确认框一致即可：两者都为空就是明文导出
        isExport -> password == confirmPassword
        // 密码选填：明文文件直接读，加密文件留空会在读取时报「请输入密码」
        else -> fileUri != null
    }

    if (!visible) return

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
            text = mode.title,
            style = AppDialogTitleStyle,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
        )

        Text(
            text = if (isExport) "文件里包含仓库密码，请注意保管。"
            else "将覆盖当前的标签、黑名单、设置和仓库清单，且无法恢复。未加密的文件无需密码。",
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
                    label = "密码（选填，留空不加密，明文导出）",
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
                    label = "配置文件密码（选填）",
                    enabled = !working
                )
            }
        }

        // 固定 24dp（一行字）：谁也不挤谁，弹窗也不跟着跳
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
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
                Text(mode.confirmLabel)
            }
        }
    }
}
