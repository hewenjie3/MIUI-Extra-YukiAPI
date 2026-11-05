package moe.chenxy.miuiextra.view.activity.compose

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import moe.chenxy.miuiextra.utils.PrefsLiveSync
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.roundToInt

private const val PREFS_MAIN = "chen_main_settings"
private const val PREFS_VIBRATOR = "chen_vibrator_settings"
private const val PREFS_VIBRATOR_EFFECT = "chen_vibrator_effect_settings"

private val VOLUME_EFFECT_LABELS = listOf("位移", "拉伸", "缩放")
private val VOLUME_EFFECT_VALUES = listOf("0", "1", "2")

private fun Context.writePref(name: String, key: String, value: Any) {
    val prefs: SharedPreferences =
        getSharedPreferences(name, Context.MODE_PRIVATE)
    prefs.edit().apply {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is String -> putString(key, value)
        }
    }.commit()
    // 写入完成后实时广播，通知注入进程（SystemUI 等）更新内存态配置
    PrefsLiveSync.notifyChanged(this, name)
}

/**
 * 与 SharedPreferences 实时同步的开关状态。
 * 页面切换返回时（ON_RESUME）从 SharedPreferences 重新读取当前值，保证多页面显示一致。
 */
@Composable
internal fun prefsSyncedBoolean(
    prefs: SharedPreferences,
    key: String,
    default: Boolean,
): MutableState<Boolean> {
    val state = remember { mutableStateOf(prefs.getBoolean(key, default)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                state.value = prefs.getBoolean(key, default)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return state
}

/**
 * MIUI Extra 设置主界面（Compose 版）。
 *
 * @param isActivated 模块是否已在 LSPosed 中激活
 * @param onRestartSystemUi 重启 SystemUI 的回调（应用手势条/音量条设置）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MiuiExtraSettingsScreen(
    isActivated: Boolean,
    onRestartSystemUi: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val main = context.getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE)
    val vib = context.getSharedPreferences(PREFS_VIBRATOR, Context.MODE_PRIVATE)
    val vibEffect = context.getSharedPreferences(PREFS_VIBRATOR_EFFECT, Context.MODE_PRIVATE)

    fun save(name: String, key: String, value: Any) = context.writePref(name, key, value)

    var vibratorEnabled by rememberSaveable { mutableStateOf(vib.getBoolean("enable_vibrator_remap", false)) }
    var vibratorStrength by rememberSaveable { mutableStateOf(vib.getInt("vibrator_remap_strength", 2)) }
    var vibratorEffectEnabled by rememberSaveable { mutableStateOf(vibEffect.getBoolean("enable_vibrator_effect_remap", false)) }

    var homeHandleAnim by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_anim", false)) }
    var homeHandleTurbo by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_anim_turbo_mode", false)) }
    var homeHandleGlass by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_glass", false)) }
    var homeHandleImmersive by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_no_space", false)) }
    var homeHandleFollow by prefsSyncedBoolean(main, "home_handle_follow_enabled", true)

    var volumeAnim by rememberSaveable { mutableStateOf(main.getBoolean("use_chen_volume_animation", false)) }
    var volumeEffect by rememberSaveable { mutableStateOf(main.getString("chen_volume_animation_effect", "0") ?: "0") }
    var volumeStepHaptic by rememberSaveable { mutableStateOf(main.getBoolean("chen_volume_step_haptic", false)) }

    var themeCompat by prefsSyncedBoolean(main, "theme_compatible_enabled", false)
    var permissionCdSkip by prefsSyncedBoolean(main, "chen_permission_countdown_skip", true)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("MIUI Extra", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = if (isActivated) "已激活 · HyperOS 增强" else "未激活：请在 LSPosed 中启用",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isActivated) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FeatureCard(
                icon = Icons.Filled.Vibration,
                title = "震动",
                subtitle = "把普通震动重映射为系统预置触感，并调节强度",
            ) {
                SwitchRow("启用震动重映射", vibratorEnabled) {
                    vibratorEnabled = it
                    save(PREFS_VIBRATOR, "enable_vibrator_remap", it)
                }
                LabeledSlider(
                    label = "震动强度",
                    value = vibratorStrength,
                    valueText = when (vibratorStrength) {
                        1 -> "弱"
                        3 -> "强"
                        else -> "标准"
                    },
                    onValueChange = {
                        vibratorStrength = it
                        save(PREFS_VIBRATOR, "vibrator_remap_strength", it)
                    },
                )
                SwitchRow("启用预置效果重映射", vibratorEffectEnabled) {
                    vibratorEffectEnabled = it
                    save(PREFS_VIBRATOR_EFFECT, "enable_vibrator_effect_remap", it)
                }
                TwoButtons(
                    left = "震动映射设置",
                    right = "效果映射设置",
                    onLeft = { context.startActivity(Intent("moe.chenxy.miuiextra.VIBRATOR_MAP").setClassName(context, "moe.chenxy.miuiextra.view.activity.VibratorRemapActivity")) },
                    onRight = { context.startActivity(Intent("moe.chenxy.miuiextra.VIBRATOR_EFFECT_MAP").setClassName(context, "moe.chenxy.miuiextra.view.activity.VibratorEffectRemapActivity")) },
                )
            }

            FeatureCard(
                icon = Icons.Filled.Gesture,
                title = "手势条",
                subtitle = "小白条动画与尺寸（进应用 / 回桌面 / 按压），支持沉浸模式",
            ) {
                SwitchRow("启用手势条动画", homeHandleAnim) {
                    homeHandleAnim = it
                    save(PREFS_MAIN, "chen_home_handle_anim", it)
                }
                SwitchRow("跟手（按住后跟随手指移动）", homeHandleFollow) {
                    homeHandleFollow = it
                    save(PREFS_MAIN, "home_handle_follow_enabled", it)
                }
                SwitchRow("Turbo 模式（更明显的位移）", homeHandleTurbo) {
                    homeHandleTurbo = it
                    save(PREFS_MAIN, "chen_home_handle_anim_turbo_mode", it)
                }
                SwitchRow("柔光玻璃", homeHandleGlass) {
                    homeHandleGlass = it
                    save(PREFS_MAIN, "chen_home_handle_glass", it)
                }
                if (homeHandleGlass) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(
                                Intent().setClassName(
                                    context,
                                    "moe.chenxy.miuiextra.view.activity.HomeHandleGlassActivity",
                                ),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("柔光玻璃参数") }
                }
                SwitchRow("沉浸模式（隐藏手势条占位）", homeHandleImmersive) {
                    homeHandleImmersive = it
                    save(PREFS_MAIN, "chen_home_handle_no_space", it)
                }
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent().setClassName(
                                context,
                                "moe.chenxy.miuiextra.view.activity.HomeHandleCustomActivity",
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("自定义手势条动画参数") }
            }

            FeatureCard(
                icon = Icons.Filled.VolumeUp,
                title = "音量条",
                subtitle = "音量面板动效风格：位移 / 拉伸 / 缩放",
            ) {
                SwitchRow("启用音量面板动效", volumeAnim) {
                    volumeAnim = it
                    save(PREFS_MAIN, "use_chen_volume_animation", it)
                }
                Text("动效风格", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VOLUME_EFFECT_LABELS.forEachIndexed { index, label ->
                        FilterChip(
                            selected = volumeEffect == VOLUME_EFFECT_VALUES[index],
                            onClick = {
                                volumeEffect = VOLUME_EFFECT_VALUES[index]
                                save(PREFS_MAIN, "chen_volume_animation_effect", VOLUME_EFFECT_VALUES[index])
                            },
                            label = { Text(label) },
                        )
                    }
                }
                SwitchRow("步进音量震动反馈（按键 + 滑块拖动）", volumeStepHaptic) {
                    volumeStepHaptic = it
                    save(PREFS_MAIN, "chen_volume_step_haptic", it)
                }
                Text(
                    text = "开启后：按音量键一档一档调整、拖动音量条滑块时均有震动反馈" +
                        "（长按与到达最大/最小本就有震动）。即时生效，无需重启 SystemUI。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FeatureCard(
                icon = Icons.Filled.Palette,
                title = "主题破解",
                subtitle = "第三方主题 / 图标 / 字体可用，付费小组件免费，去除商店广告",
            ) {
                SwitchRow("启用主题破解", themeCompat) {
                    themeCompat = it
                    save(PREFS_MAIN, "theme_compatible_enabled", it)
                }
                Text(
                    text = "功能：第三方 .mtz 主题 / 图标 / 字体可正常应用；" +
                        "付费小组件视为免费；隐藏主题商店广告与推荐位。" +
                        "更改后需重启手机。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FeatureCard(
                icon = Icons.Filled.Timer,
                title = "权限确认",
                subtitle = "去掉危险权限弹窗的读秒等待",
            ) {
                SwitchRow("去除权限确认读秒", permissionCdSkip) {
                    permissionCdSkip = it
                    save(PREFS_MAIN, "chen_permission_countdown_skip", it)
                }
                Text(
                    text = "开启后，无障碍 / 通知使用权 / 隐私授权等危险权限确认弹窗不再倒计时，" +
                        "勾选风险确认后即可直接点「确定」。默认开启，改动后下次弹窗即时生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedButton(
                onClick = onRestartSystemUi,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("重启 SystemUI 以应用手势条 / 音量条设置")
            }

            Text(
                text = "改动手势条与音量条后需重启 SystemUI；震动映射即时生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 手势条柔光玻璃参数二级页。
 *
 * @param onBack 返回上一级
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeHandleGlassScreen(onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val main = context.getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE)

    fun save(key: String, value: Any) = context.writePref(PREFS_MAIN, key, value)

    var glassEnabled by prefsSyncedBoolean(main, "chen_home_handle_glass", false)
    var glassFillAlpha by rememberSaveable { mutableStateOf(main.getInt("chen_glass_fill_alpha", 20)) }
    var glassBlurSmall by rememberSaveable { mutableStateOf(main.getInt("chen_glass_blur_small", 18)) }
    var glassBlurBig by rememberSaveable { mutableStateOf(main.getInt("chen_glass_blur_big", 76)) }
    var glassEdge by rememberSaveable { mutableStateOf(main.getInt("chen_glass_edge", 75)) }
    var glassSheen by rememberSaveable { mutableStateOf(main.getInt("chen_glass_sheen", 55)) }
    var glassTopLight by rememberSaveable { mutableStateOf(main.getInt("chen_glass_top_light", 90)) }
    var glassBottomDark by rememberSaveable { mutableStateOf(main.getInt("chen_glass_bottom_dark", 30)) }
    var glassTint by rememberSaveable { mutableStateOf(main.getInt("chen_glass_tint", 0)) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("柔光玻璃", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FeatureCard(
                icon = Icons.Filled.Palette,
                title = "玻璃参数",
                subtitle = "拖动即时预览，无需重启 SystemUI",
            ) {
                SwitchRow("启用柔光玻璃", glassEnabled) {
                    glassEnabled = it
                    save("chen_home_handle_glass", it)
                }
                ParamSlider("通透度", glassFillAlpha, 0..100, "${glassFillAlpha}%") {
                    glassFillAlpha = it
                    save("chen_glass_fill_alpha", it)
                }
                ParamSlider("模糊 · 小半径", glassBlurSmall, 0..60, "${glassBlurSmall}px") {
                    glassBlurSmall = it
                    save("chen_glass_blur_small", it)
                }
                ParamSlider("模糊 · 大半径", glassBlurBig, 0..240, "${glassBlurBig}px") {
                    glassBlurBig = it
                    save("chen_glass_blur_big", it)
                }
                ParamSlider("棱边强度", glassEdge, 0..100, "${glassEdge}%") {
                    glassEdge = it
                    save("chen_glass_edge", it)
                }
                ParamSlider("反光强度", glassSheen, 0..100, "${glassSheen}%") {
                    glassSheen = it
                    save("chen_glass_sheen", it)
                }
                ParamSlider("顶部提亮", glassTopLight, 0..100, "${glassTopLight}%") {
                    glassTopLight = it
                    save("chen_glass_top_light", it)
                }
                ParamSlider("底部压暗", glassBottomDark, 0..100, "${glassBottomDark}%") {
                    glassBottomDark = it
                    save("chen_glass_bottom_dark", it)
                }
                TintChips(glassTint) {
                    glassTint = it
                    save("chen_glass_tint", it)
                }
                OutlinedButton(
                    onClick = {
                        glassFillAlpha = 20
                        save("chen_glass_fill_alpha", 20)
                        glassBlurSmall = 18
                        save("chen_glass_blur_small", 18)
                        glassBlurBig = 76
                        save("chen_glass_blur_big", 76)
                        glassEdge = 75
                        save("chen_glass_edge", 75)
                        glassSheen = 55
                        save("chen_glass_sheen", 55)
                        glassTopLight = 90
                        save("chen_glass_top_light", 90)
                        glassBottomDark = 30
                        save("chen_glass_bottom_dark", 30)
                        glassTint = 0
                        save("chen_glass_tint", 0)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("恢复推荐参数") }
                Text(
                    "提示：小白条只有十几像素高，参数变化幅度有限；拖动滑杆后小白条即时生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FeatureCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ParamSlider(
    label: String,
    value: Int,
    range: IntRange,
    valueText: String,
    onValueChange: (Int) -> Unit,
) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(valueText, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.roundToInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
}

/** 玻璃色调选择：一排圆形色块 */
@Composable
private fun TintChips(selected: Int, onSelect: (Int) -> Unit) {
    val colors = intArrayOf(
        0xFFFFFFFF.toInt(),
        0xFFBFD8FF.toInt(),
        0xFFBFF6F0.toInt(),
        0xFFFFE6BF.toInt(),
        0xFFE3C9FF.toInt(),
    )
    val labels = listOf("白", "冷蓝", "冰青", "暖金", "浅紫")
    Column {
        Text("玻璃色调")
        Row(
            modifier = Modifier.padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            colors.forEachIndexed { index, argb ->
                val isSelected = index == selected
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(argb))
                        .border(
                            width = if (isSelected) 3.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                            shape = CircleShape,
                        )
                        .clickable { onSelect(index) },
                )
            }
        }
        Text(
            labels.getOrElse(selected) { labels[0] },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Int,
    valueText: String,
    onValueChange: (Int) -> Unit,
) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(valueText, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.roundToInt()) },
            valueRange = 1f..3f,
            steps = 1,
        )
    }
}

@Composable
private fun TwoButtons(
    left: String,
    right: String,
    onLeft: () -> Unit,
    onRight: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = onLeft, modifier = Modifier.weight(1f)) { Text(left) }
        OutlinedButton(onClick = onRight, modifier = Modifier.weight(1f)) { Text(right) }
    }
}
