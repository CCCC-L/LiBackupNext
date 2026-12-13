package com.cc.libackupnext.ui.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.cc.libackupnext.service.tags.TagOrder
import com.cc.libackupnext.ui.component.AddTagChip
import com.cc.libackupnext.ui.component.AppSurfaceDialog
import com.cc.libackupnext.ui.component.TagChip
import com.cc.libackupnext.ui.component.ToggleTagChip

/** 单个标签最长多少个字。够用，又能挡住「把整段话当标签」的输入。 */
private const val MaxTagLength = 12

/**
 * 批量改标签的弹窗。
 *
 * 结构照「已选 / 可添加」两段来分：
 * 上面是结果（这批应用将拥有的标签），下面是候选（库里还没加上的）。

 * @param packages 这次要改的包名
 * @param tagMap 全量「包名 -> 标签」，用来算初始草稿
 * @param allTags 标签库里的全部标签（只被别的应用用着的也要列出来，才能复用）
 * @param usage 标签 -> 有多少应用在用，显示在建议 chip 上
 * @param onConfirm 确定：这批应用最终的标签集
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditTagsDialog(
    packages: List<String>,
    tagMap: Map<String, Set<String>>,
    allTags: List<String>,
    usage: Map<String, Int>,
    onConfirm: (tags: Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember {
        mutableStateOf(packages.flatMap { tagMap[it].orEmpty() }.toSet())
    }
    var input by remember { mutableStateOf("") }

    val suggestions = remember(allTags, draft) { allTags.filterNot { it in draft } }

    fun commitInput() {
        val raw = input.trim()
        if (raw.isEmpty()) return
        val text = raw.take(MaxTagLength)
        // 忽略大小写复用已有的，别让 "Work" 和 "work" 变成两个标签
        val target = (draft + allTags).firstOrNull { it.equals(text, ignoreCase = true) } ?: text
        draft = draft + target
        input = ""
    }

    AppSurfaceDialog(onDismissRequest = onDismiss, title = "标签") {
        if (packages.size > 1) {
            Text(
                text = "${packages.size} 个应用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        // 输入容器：和顶栏搜索框同一套（16dp 圆角 + surfaceContainerHighest）
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHighest
        ) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 132.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                draft.sortedWith(TagOrder).forEach { tag ->
                    TagChip(text = tag, onRemove = { draft = draft - tag })
                }
                BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { commitInput() }),
                    modifier = Modifier
                        // 只有整行真的放不下才被 FlowRow 挤到下一行
                        .weight(1f)
                        .heightIn(min = 32.dp)
                        // 中文输入法下回车常被 IME 拿去确认候选词：软键盘走 onDone，
                        .onPreviewKeyEvent { event ->
                            val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                            if (enter && event.type == KeyEventType.KeyDown) {
                                commitInput()
                                true
                            } else {
                                false
                            }
                        },
                    decorationBox = { inner ->
                        Box(
                            modifier = Modifier.heightIn(min = 32.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (input.isEmpty()) {
                                Text(
                                    text = "添加标签",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            inner()
                        }
                    }
                )
            }
        }

        if (suggestions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HorizontalDivider(
                    modifier = Modifier.weight(1f),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
                Text(
                    text = "可添加",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 10.dp)
                )
                HorizontalDivider(
                    modifier = Modifier.weight(1f),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
            }

            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                suggestions.forEach { tag ->
                    AddTagChip(
                        text = tag,
                        count = usage[tag] ?: 0,
                        onClick = { draft = draft + tag }
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                onClick = {
                    // 输入框里还留着字就直接确定：先把它们变成标签，再交出去。
                    if (input.isNotBlank()) commitInput()
                    onConfirm(draft)
                }
            ) {
                Text("确定")
            }
        }
    }
}

/**
 * 按标签筛选的弹窗：多选，**同时具备**选中的所有标签才显示。
 *
 * 点标签即时生效（弹窗后面的列表当场变），所以没有「预览 / 提交」的区别：
 * - 确定 = 关掉弹窗，保留当前筛选
 * - 取消 / 点空白 = 清除筛选，列表恢复全量
 *
 * @param counts 标签 -> 命中应用数；同时决定列哪些标签（只列当前列表里出现过的）
 * @param selected 当前生效的标签组合
 * @param countFor 同时具备这组标签的应用有多少个（底部实时数字）
 */
@Composable
fun TagFilterDialog(
    counts: Map<String, Int>,
    selected: Set<String>,
    countFor: (Set<String>) -> Int,
    onSelect: (Set<String>) -> Unit,
    onConfirm: () -> Unit,
    onClear: () -> Unit,
) {
    val tags = remember(counts) { counts.keys.sortedWith(TagOrder) }
    val matched = countFor(selected)

    // 点空白 / 返回键都走 onClear：这个弹窗不存在「什么都不做地关掉」
    AppSurfaceDialog(onDismissRequest = onClear, title = "按标签筛选") {
        if (tags.isEmpty()) {
            Text(
                text = "还没有标签。给应用打上标签后，这里会列出来。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            // chip 而不是复选列表：和「更改标签」弹窗是同一套语言，
            // 选中即实底，点一下就地切换，不用满屏找对勾
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                tags.forEach { tag ->
                    ToggleTagChip(
                        text = tag,
                        count = counts[tag] ?: 0,
                        selected = tag in selected,
                        onClick = {
                            onSelect(if (tag in selected) selected - tag else selected + tag)
                        }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = if (selected.isEmpty()) {
                "未选择标签"
            } else {
                "同时具备 ${selected.size} 个标签：$matched 个应用"
            },
            style = MaterialTheme.typography.bodySmall,
            // 勾出空组合时把数字标红：AND 很容易勾出 0 个，得让人看见原因
            color = if (selected.isNotEmpty() && matched == 0) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onClear) { Text("取消") }
            // 空集 = 不筛选，和取消的结果一样，没理由禁用；勾了却命中 0 个才拦
            TextButton(
                onClick = onConfirm,
                enabled = selected.isEmpty() || matched > 0
            ) {
                Text("确定")
            }
        }
    }
}
