package com.cc.libackupnext.ui.theme

import android.app.WallpaperManager
import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamicColorScheme
import com.materialkolor.dynamiccolor.ColorSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** 系统 / 壁纸都取不到种子色时的兜底：项目原来的品牌蓝。 */
val BrandSeedColor = Color(0xFF3B5B9B)

/**
 * 取一个跟随系统壁纸的种子色。
 * 只在启动时取一次种子色，不监听壁纸变化；换壁纸后需重建 Activity 才会刷新。
 */
fun systemSeedColor(context: Context): Color {
    val systemPrimary = runCatching { dynamicLightColorScheme(context).primary }.getOrNull()
    if (systemPrimary != null) return systemPrimary

    val argb = runCatching {
        WallpaperManager.getInstance(context)
            .getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            ?.primaryColor
            ?.toArgb()
    }.getOrNull()
    if (argb != null) return Color(argb)

    return BrandSeedColor
}

/** "system" 走壁纸，其余按 6 位 RRGGBB 解析；解析失败退回品牌蓝。 */
fun resolveSeedColor(key: String, context: Context): Color =
    if (key == "system") {
        systemSeedColor(context)
    } else {
        runCatching { Color(android.graphics.Color.parseColor("#$key")) }
            .getOrDefault(BrandSeedColor)
    }

/**
 * 系统动态配色里的 6 个调色板关键色。
 *
 * 对齐参考 App 的做法：它不是把系统 primary 当成单一种子重新推导整套色板（二次取色
 * 会让 secondary / tertiary / neutral 全跟着 primary 跑），而是把系统的 6 个角色色直接
 * 作为 material-kolor 的 primary / secondary / tertiary / neutral / neutralVariant /
 * error 覆盖色传进去，style / specVersion 仍由用户设置决定。
 */
data class SystemPaletteColors(
    val primary: Color,
    val secondary: Color,
    val tertiary: Color,
    val neutral: Color,
    val neutralVariant: Color,
    val error: Color,
)

/**
 * 按深浅模式取系统动态配色并抽出 6 个关键色。
 * 只在启动时取一次，不监听壁纸变化；取不到返回 null，由调用方退回单色种子路径。
 */
fun systemPaletteColors(context: Context, darkTheme: Boolean): SystemPaletteColors? {
    return runCatching {
        val scheme = if (darkTheme) {
            dynamicDarkColorScheme(context)
        } else {
            dynamicLightColorScheme(context)
        }
        SystemPaletteColors(
            primary = scheme.primary,
            secondary = scheme.secondary,
            tertiary = scheme.tertiary,
            neutral = scheme.surface,
            neutralVariant = scheme.surfaceVariant,
            error = scheme.error,
        )
    }.getOrNull()
}

/**
 * 参考 App 的 SPEC_2025 兼容处理：2025 规范只支持这 4 种 PaletteStyle，
 * 其余风格自动回退到 SPEC_2021（设置页仍显示用户选中的值）。
 */
private fun effectiveSpecVersion(
    specVersion: ColorSpec.SpecVersion,
    style: PaletteStyle,
): ColorSpec.SpecVersion =
    if (specVersion == ColorSpec.SpecVersion.SPEC_2025 &&
        style != PaletteStyle.TonalSpot &&
        style != PaletteStyle.Neutral &&
        style != PaletteStyle.Vibrant &&
        style != PaletteStyle.Expressive
    ) {
        ColorSpec.SpecVersion.SPEC_2021
    } else {
        specVersion
    }

private data class SchemeKey(
    val darkTheme: Boolean,
    val seedColor: Color,
    val style: PaletteStyle,
    val specVersion: ColorSpec.SpecVersion,
    val systemPalette: SystemPaletteColors?,
)

/** SPEC_2025 的 tMaxC 二分求解很重，绝不能在主线程算：后台算好缓存，并发共享同一 Deferred。 */
private val schemeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val schemeCache = ConcurrentHashMap<SchemeKey, ColorScheme>()
private val schemeInflight = ConcurrentHashMap<SchemeKey, Deferred<ColorScheme>>()

private fun computeAppColorScheme(key: SchemeKey): ColorScheme {
    val spec = effectiveSpecVersion(key.specVersion, key.style)
    val generated = if (key.systemPalette != null) {
        // 6 个调色板全部由系统色指定，seedColor 不参与生成（参考 App 传透明色）。
        dynamicColorScheme(
            seedColor = Color.Transparent,
            isDark = key.darkTheme,
            primary = key.systemPalette.primary,
            secondary = key.systemPalette.secondary,
            tertiary = key.systemPalette.tertiary,
            neutral = key.systemPalette.neutral,
            neutralVariant = key.systemPalette.neutralVariant,
            error = key.systemPalette.error,
            style = key.style,
            specVersion = spec,
        )
    } else {
        dynamicColorScheme(
            seedColor = key.seedColor,
            isDark = key.darkTheme,
            style = key.style,
            specVersion = spec,
        )
    }
    // 暗色下把页面底与列表/卡片层分开：页面底（background、surfaceContainer）
    // 用较暗的一层，列表项与卡片（surface）用更亮的 surfaceBright。
    // 亮色保持原生成结果（surface 本身就是卡片色）。
    return if (key.darkTheme) {
        generated.copy(
            background = generated.surfaceContainer,
            surface = generated.surfaceBright,
        )
    } else {
        generated
    }
}

// ==================== 磁盘色板缓存 ====================
// dynamicColorScheme 是纯函数，输入相同结果必相同。SPEC_2025 的 HCT 求解要跑数百毫秒，
// 把结果（48 个 ARGB）按完整输入签名写进独立的轻量 SharedPreferences：冷启动几毫秒即可读回，
// 首帧直接拿到最终色板，不画过渡底色框，也不在启动时后台重算抢 CPU。

private const val DISK_CACHE_PREFS = "app_color_scheme_disk"
private const val DISK_KEY_TAG = "cache_tag"
private const val DISK_KEY_COLORS = "cache_colors"
private const val COLOR_COUNT = 48

private fun SchemeKey.cacheTag(): String {
    val sysColors = systemPalette?.let { p ->
        listOf(p.primary, p.secondary, p.tertiary, p.neutral, p.neutralVariant, p.error)
            .joinToString(",") { it.toArgb().toString() }
    }.orEmpty()
    return "$darkTheme|${seedColor.toArgb()}|${style.name}|${specVersion.name}|$sysColors"
}

// 两组顺序必须保持一致：严格按 ColorScheme 主构造函数的参数顺序排列（共 48 个）
private fun ColorScheme.colorValues(): List<Color> = listOf(
    primary, onPrimary, primaryContainer, onPrimaryContainer, inversePrimary,
    secondary, onSecondary, secondaryContainer, onSecondaryContainer,
    tertiary, onTertiary, tertiaryContainer, onTertiaryContainer,
    background, onBackground, surface, onSurface, surfaceVariant, onSurfaceVariant,
    surfaceTint, inverseSurface, inverseOnSurface,
    error, onError, errorContainer, onErrorContainer, outline, outlineVariant, scrim,
    surfaceBright, surfaceDim, surfaceContainer, surfaceContainerHigh,
    surfaceContainerHighest, surfaceContainerLow, surfaceContainerLowest,
    primaryFixed, primaryFixedDim, onPrimaryFixed, onPrimaryFixedVariant,
    secondaryFixed, secondaryFixedDim, onSecondaryFixed, onSecondaryFixedVariant,
    tertiaryFixed, tertiaryFixedDim, onTertiaryFixed, onTertiaryFixedVariant,
)

private fun ColorScheme.toCsv(): String =
    colorValues().joinToString(",") { it.toArgb().toString() }

private fun String.toColorScheme(): ColorScheme? {
    val parts = split(",")
    if (parts.size != COLOR_COUNT) return null
    val c = runCatching { parts.map { Color(it.toInt()) } }.getOrNull() ?: return null
    return ColorScheme(
        c[0], c[1], c[2], c[3], c[4],
        c[5], c[6], c[7], c[8], c[9],
        c[10], c[11], c[12], c[13], c[14],
        c[15], c[16], c[17], c[18], c[19],
        c[20], c[21], c[22], c[23], c[24],
        c[25], c[26], c[27], c[28], c[29],
        c[30], c[31], c[32], c[33], c[34],
        c[35], c[36], c[37], c[38], c[39],
        c[40], c[41], c[42], c[43], c[44],
        c[45], c[46], c[47],
    )
}

private fun loadDiskCache(context: Context, key: SchemeKey): ColorScheme? = runCatching {
    val prefs = context.getSharedPreferences(DISK_CACHE_PREFS, Context.MODE_PRIVATE)
    if (prefs.getString(DISK_KEY_TAG, null) != key.cacheTag()) return null
    prefs.getString(DISK_KEY_COLORS, null)?.toColorScheme()
}.getOrNull()

private fun saveDiskCache(context: Context, key: SchemeKey, scheme: ColorScheme) {
    runCatching {
        context.getSharedPreferences(DISK_CACHE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(DISK_KEY_TAG, key.cacheTag())
            .putString(DISK_KEY_COLORS, scheme.toCsv())
            .apply()
    }
}

private suspend fun getAppColorScheme(key: SchemeKey, appContext: Context): ColorScheme {
    schemeCache[key]?.let { return it }
    val deferred = schemeInflight.computeIfAbsent(key) {
        schemeScope.async {
            computeAppColorScheme(key).also {
                schemeCache[key] = it
                saveDiskCache(appContext, key, it)
            }
        }
    }
    return try {
        deferred.await()
    } finally {
        if (deferred.isCompleted) schemeInflight.remove(key, deferred)
    }
}

private fun currentSchemeKey(context: Context, darkTheme: Boolean): SchemeKey {
    val seedKey = ThemeSettings.seedKey
    return SchemeKey(
        darkTheme = darkTheme,
        seedColor = resolveSeedColor(seedKey, context),
        style = ThemeSettings.style,
        specVersion = ThemeSettings.specVersion,
        systemPalette = if (seedKey == "system") systemPaletteColors(context, darkTheme) else null,
    )
}

/**
 * Application.onCreate 启动预热：同步把命中的磁盘色板装进内存缓存（几毫秒，远低于重算 HCT），
 * 首帧组合即可同步命中；未命中（首次启动或改过主题配置）才放后台计算并落盘。
 */
fun prewarmAppColorScheme(context: Context, darkTheme: Boolean) {
    val appContext = context.applicationContext
    val key = currentSchemeKey(appContext, darkTheme)
    val cached = loadDiskCache(appContext, key)
    if (cached != null) {
        schemeCache[key] = cached
    } else {
        schemeScope.launch { getAppColorScheme(key, appContext) }
    }
}

/**
 * 全项目唯一的 ColorScheme 生成入口（磁盘缓存优先，未命中后台异步生成）。
 *
 * 返回 null 仅表示当前 key 尚未算好且无磁盘缓存（调用方先画同色底兜底）；后续换主题时保留上一份色板，
 * 直到新色板算好再切，不在设置页闪空白。
 */
@Composable
fun rememberAppColorScheme(
    darkTheme: Boolean,
    seedColor: Color,
    style: PaletteStyle = PaletteStyle.TonalSpot,
    specVersion: ColorSpec.SpecVersion = ColorSpec.SpecVersion.SPEC_2025,
    systemPalette: SystemPaletteColors? = null,
): ColorScheme? {
    val key = remember(seedColor, darkTheme, style, specVersion, systemPalette) {
        SchemeKey(darkTheme, seedColor, style, specVersion, systemPalette)
    }
    val appContext = LocalContext.current.applicationContext
    val state = remember { mutableStateOf(schemeCache[key]) }
    LaunchedEffect(key) {
        // getAppColorScheme 内部先查内存缓存，命中时同步返回；state 值相等不会触发额外重组
        state.value = getAppColorScheme(key, appContext)
    }
    return state.value
}
