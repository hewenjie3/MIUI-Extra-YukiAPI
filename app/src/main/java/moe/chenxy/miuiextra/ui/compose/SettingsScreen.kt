package moe.chenxy.miuiextra.ui.compose

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import moe.chenxy.miuiextra.data.prefs.GlassSettings
import moe.chenxy.miuiextra.data.prefs.PrefsLiveSync
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt

private const val PREFS_MAIN = "chen_main_settings"
private const val PREFS_VIBRATOR = "chen_vibrator_settings"
private const val PREFS_VIBRATOR_EFFECT = "chen_vibrator_effect_settings"

private val VOLUME_EFFECT_LABELS = listOf("位移", "拉伸", "缩放")
private val VOLUME_EFFECT_VALUES = listOf("0", "1", "2")

private fun Context.writePref(name: String, key: String, value: Any) {
    // 写入 + 广播统一由 PrefsLiveSync 负责，避免各页面手写一套
    PrefsLiveSync.write(this, name, key, value)
}

/**
 * 与 SharedPreferences 实时同步的开关状态。
 * 页面切换返回时（ON_RESUME）从 SharedPreferences 重新读取当前值，保证多页面显示一致。
 */
@Composable
private fun <T> prefsSyncedValue(read: () -> T): MutableState<T> {
    val state = remember { mutableStateOf(read()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                state.value = read()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return state
}

@Composable
internal fun prefsSyncedBoolean(
    prefs: SharedPreferences,
    key: String,
    default: Boolean,
): MutableState<Boolean> =
    prefsSyncedValue { prefs.getBoolean(key, default) }

@Composable
internal fun prefsSyncedInt(
    prefs: SharedPreferences,
    key: String,
    default: Int,
): MutableState<Int> =
    prefsSyncedValue { prefs.getInt(key, default) }

/**
 * MIUI Extra 设置主界面（Compose 版）。
 *
 * @param isActivated 是否已连接 libxposed 服务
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

    // 震动三项在 VibratorRemapActivity / VibratorEffectRemapActivity 中也可修改，
    // 必须按 ON_RESUME 回读，否则返回主页面后显示的仍是旧值
    var vibratorEnabled by prefsSyncedBoolean(vib, "enable_vibrator_remap", false)
    var vibratorStrength by prefsSyncedInt(vib, "vibrator_remap_strength", 2)
    var vibratorEffectEnabled by prefsSyncedBoolean(vibEffect, "enable_vibrator_effect_remap", false)

    var homeHandleAnim by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_anim", false)) }
    var homeHandleTurbo by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_anim_turbo_mode", false)) }
    var homeHandleImmersive by rememberSaveable { mutableStateOf(main.getBoolean("chen_home_handle_no_space", false)) }
    var homeHandleFollow by prefsSyncedBoolean(main, "home_handle_follow_enabled", true)
    var liquidGlass by prefsSyncedBoolean(main, GlassSettings.KEY_ENABLED, false)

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
                            text = if (isActivated) "libxposed 服务已连接 · HyperOS 增强"
                            else "libxposed 服务未连接：请确认模块已启用",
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
                    onValueChange = { vibratorStrength = it },
                    onValueChangeFinished = {
                        save(PREFS_VIBRATOR, "vibrator_remap_strength", vibratorStrength)
                    },
                )
                SwitchRow("启用预置效果重映射", vibratorEffectEnabled) {
                    vibratorEffectEnabled = it
                    save(PREFS_VIBRATOR_EFFECT, "enable_vibrator_effect_remap", it)
                }
                TwoButtons(
                    left = "震动映射设置",
                    right = "效果映射设置",
                    onLeft = { context.startActivity(Intent("moe.chenxy.miuiextra.VIBRATOR_MAP").setClassName(context, "moe.chenxy.miuiextra.ui.VibratorRemapActivity")) },
                    onRight = { context.startActivity(Intent("moe.chenxy.miuiextra.VIBRATOR_EFFECT_MAP").setClassName(context, "moe.chenxy.miuiextra.ui.VibratorEffectRemapActivity")) },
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
                if (homeHandleAnim) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(
                                Intent().setClassName(
                                    context,
                                    "moe.chenxy.miuiextra.ui.HomeHandleCustomActivity",
                                ),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("自定义手势条动画参数") }
                }
                SwitchRow("跟手（按住后跟随手指移动）", homeHandleFollow) {
                    homeHandleFollow = it
                    save(PREFS_MAIN, "home_handle_follow_enabled", it)
                }
                SwitchRow("Turbo 模式（更明显的位移）", homeHandleTurbo) {
                    homeHandleTurbo = it
                    save(PREFS_MAIN, "chen_home_handle_anim_turbo_mode", it)
                }
                SwitchRow("沉浸模式（隐藏手势条占位）", homeHandleImmersive) {
                    homeHandleImmersive = it
                    save(PREFS_MAIN, "chen_home_handle_no_space", it)
                }
                if (homeHandleImmersive) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(
                                Intent().setClassName(
                                    context,
                                    "moe.chenxy.miuiextra.ui.LiftAppPickerActivity",
                                ),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("应用内抬高（保留系统占位）") }
                    Text(
                        text = "选中的应用在沉浸模式下仍保留系统原始占位：底栏按钮不会被小白条遮挡，" +
                            "长按也不会落进底部手势区；未选中的应用保持沉浸透明。默认：微信、抖音。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (homeHandleAnim) {
                    SwitchRow("启用液态玻璃", liquidGlass) {
                        liquidGlass = it
                        save(PREFS_MAIN, GlassSettings.KEY_ENABLED, it)
                    }
                    if (liquidGlass) {
                        OutlinedButton(
                            onClick = {
                                context.startActivity(
                                    Intent().setClassName(
                                        context,
                                        "moe.chenxy.miuiextra.ui.HomeHandleGlassActivity",
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("液态玻璃参数") }
                    }
                }
            }

            FeatureCard(
                icon = Icons.AutoMirrored.Filled.VolumeUp,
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

            FeatureCard(
                icon = Icons.Filled.PhotoLibrary,
                title = "任意门",
                subtitle = "提取当前页面图片并保存或分享（仅静态图片）",
            ) {
                Text(
                    text = "在快捷设置面板添加「任意门」磁贴；点击磁贴提取当前页面图片，支持保存到相册或经系统分享面板分享。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent().setClassName(
                                context,
                                "moe.chenxy.miuiextra.ui.AnyDoorSettingsActivity",
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("任意门设置") }
            }

            OutlinedButton(
                onClick = onRestartSystemUi,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("重启 SystemUI 以应用手势条总开关 / 沉浸留白")
            }

            Text(
                text = "手势条总开关与沉浸留白需重启 SystemUI；动画参数、液态玻璃、音量条与震动映射即时生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
private fun LabeledSlider(
    label: String,
    value: Int,
    valueText: String,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(valueText, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.roundToInt()) },
            onValueChangeFinished = onValueChangeFinished,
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