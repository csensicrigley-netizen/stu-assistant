package com.stuassistant.app.nativeapp

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.shapes.Capsule
import com.stuassistant.app.BuildConfig

/** The preview has no account, update or export routes. All enabled preferences are real. */
@Composable
internal fun PreviewPersonalScreen(store: NativeStore, s: NativeState, onNavigate: (String) -> Unit) {
    val c = LocalNativeColors.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    NPage("我的", actions = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            NativeIcon("shield", c.brand, size = 17.dp)
            NText("本地预览", 13, muted = true)
        }
    }) {
        NativeAppearancePreferences(store, s)
        NativeFeedbackSettings(store, s)
        NCard(animateSize = true, verticalSpacing = 8.dp) {
            NRow(
                title = "重看开场",
                subtitle = "体验欢迎页与示例登录",
                leadingIcon = "shield",
                onClick = { onNavigate("preview-entry") },
            )
            NDivider()
            NRow(
                title = "安排今天",
                subtitle = "添加日程或拖动事项",
                leadingIcon = "items",
                onClick = { onNavigate("items:today") },
            )
            NDivider()
            NRow(
                title = "关于预览版",
                leadingIcon = "info",
                subtitle = BuildConfig.VERSION_NAME,
                trailingIcon = if (expanded) "chevron-up" else "chevron-down",
                onClick = { expanded = !expanded },
            )
            if (expanded) {
                NText("课程、通知、成绩和作业均为示例。新建的事项和偏好仅保留在这份预览版中，卸载后会清除。", 14)
                NText("预览版没有联网权限，无法登录、同步或接收更新。正式版的数据不受影响。", 14, muted = true)
            }
        }
    }
}

@Composable
internal fun PreviewAppearanceButton(onOpen: () -> Unit) {
    val c = LocalNativeColors.current
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .nativeCardAction(onOpen, shape = Capsule())
            .semantics(mergeDescendants = true) { contentDescription = "本地预览，打开外观与触感" }
            .nativeGlassCard(24, elevated = false)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        NativeIcon("palette", c.brand, size = 18.dp)
        NText("预览", 13, bold = true, color = c.ink)
    }
}
