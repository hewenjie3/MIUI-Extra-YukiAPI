package moe.chenxy.miuiextra.ui.compose

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import moe.chenxy.miuiextra.util.ChenUtils
import moe.chenxy.miuiextra.data.prefs.DefaultSettings
import moe.chenxy.miuiextra.data.prefs.GlassSettings
import moe.chenxy.miuiextra.data.prefs.PrefsLiveSync
import kotlin.math.roundToInt

private const val PREFS_MAIN = "chen_main_settings"
private const val PREFS_VIBRATOR = "chen_vibrator_settings"
private const val PREFS_VIBRATOR_EFFECT = "chen_vibrator_effect_settings"

private fun Context.prefs(name: String): SharedPreferences =
    getSharedPreferences(name, Context.MODE_PRIVATE)

// 效果 ID -> 显示名映射（公开 API 实测有效范围 0-9）
private val VIBRATOR_EFFECTS = listOf(
    0 to "轻点",
    1 to "双击",
    2 to "轻微",
    3 to "闷响",
    4 to "重敲",
    5 to "超重敲",
    6 to "效果6",
    7 to "效果7",
    8 to "效果8",
    9 to "效果9",
)

// 小米线性马达扩展波形（HAL supportedEffects 实测：401-410、521），
// 重映射在 system_server 改写 effectId，无 API 白名单限制
private val XIAOMI_WAVEFORMS = listOf(
    401 to "波形401",
    402 to "波形402",
    403 to "波形403",
    404 to "波形404",
    405 to "波形405",
    406 to "波形406",
    407 to "波形407",
    408 to "波形408",
    409 to "波形409",
    410 to "波形410",
    521 to "波形521",
)

/** MODIFIED: 自定义效果 ID 上限（覆盖 HAL 支持的全部范围：标准 0-9 + 扩展 10-216 + 401-410 + 521） */
private const val MAX_CUSTOM_EFFECT_ID = 600

/** ID 转显示名，超出已知范围（历史遗留配置或自定义 ID）显示"效果#N" */
private fun effectName(id: Int): String =
    VIBRATOR_EFFECTS.firstOrNull { it.first == id }?.second
        ?: XIAOMI_WAVEFORMS.firstOrNull { it.first == id }?.second
        ?: "效果#$id"

/**
 * MODIFIED: 效果选择弹窗——三段式：标准效果 / 小米扩展波形 / 自定义 ID，
 *  每项可试听（高位 ID 走 createPredefined 透传，实测有效），点击行即选中。
 */
@Composable
private fun EffectPickerDialog(
    title: String,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var customId by rememberSaveable { mutableStateOf("") }
    val customParsed = customId.toIntOrNull()?.takeIf { it in 0..MAX_CUSTOM_EFFECT_ID }

    @Composable
    fun EffectRow(id: Int, name: String) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onSelect(id) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(name, Modifier.weight(1f), fontWeight = FontWeight.Medium)
            TextButton(onClick = { ChenUtils.performVibrateAnyIndex(context, id) }) {
                Text("试听")
            }
        }
    }

    /**
     * MODIFIED: 选择器分区标题——标题下附带一行说明注释，
     *  告知用户各分区效果的机型差异（标准效果全机型通用，
     *  小米扩展波形与自定义 ID 效果因马达硬件而异）。
     */
    @Composable
    fun EffectSectionHeader(title: String, subtitle: String, topPadding: Dp = 4.dp) {
        Column(Modifier.padding(top = topPadding)) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                EffectSectionHeader(
                    title = "标准效果",
                    subtitle = "系统预置触感，所有 HyperOS 设备均支持",
                )
                VIBRATOR_EFFECTS.forEach { (id, name) -> EffectRow(id, name) }
                EffectSectionHeader(
                    title = "小米扩展波形",
                    subtitle = "线性马达专属富触感，仅部分机型支持；试听无震动即代表本机不支持",
                    topPadding = 8.dp,
                )
                XIAOMI_WAVEFORMS.forEach { (id, name) -> EffectRow(id, name) }
                EffectSectionHeader(
                    title = "自定义 ID（可探索 10-216 区间波形）",
                    subtitle = "效果因机型马达而异，试听能震即可选用；列表所选效果在其他设备上可能不同",
                    topPadding = 8.dp,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IntField(
                        label = "ID (0-$MAX_CUSTOM_EFFECT_ID)",
                        value = customId,
                        onValueChange = { customId = it },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { customParsed?.let { ChenUtils.performVibrateAnyIndex(context, it) } },
                        enabled = customParsed != null,
                    ) { Text("试听") }
                    TextButton(
                        onClick = { customParsed?.let(onSelect) },
                        enabled = customParsed != null,
                    ) { Text("选用") }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun IntField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    allowNegative: Boolean = false,
    onCommit: (() -> Unit)? = null,
) {
    val commit = onCommit
    OutlinedTextField(
        value = value,
        // MODIFIED: 允许偏移类字段输入负号（原实现对 '-' 直接丢弃，导致无法自定义向上/向左）
        onValueChange = { s ->
            val valid = if (allowNegative) s.matches(Regex("-?\\d*")) else s.matches(Regex("\\d*"))
            if (valid) onValueChange(s)
        },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        modifier = modifier.then(
            // 失焦时收敛：越界/非法输入回写为实际生效值，避免显示与实际不一致
            if (commit == null) Modifier
            else Modifier.onFocusChanged { focus -> if (!focus.isFocused) commit() }
        ),
    )
}

/**
 * 震动重映射页：开关 + 强度 + 五档「时长区间 -> 效果ID」。
 */
@Composable
fun VibratorRemapScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = context.prefs(PREFS_VIBRATOR)
    var enabled by rememberSaveable { mutableStateOf(prefs.getBoolean("enable_vibrator_remap", false)) }
    var strength by rememberSaveable { mutableStateOf(prefs.getInt("vibrator_remap_strength", 2)) }
    val rangeKeys = remember {
        listOf("map_range_1_10", "map_range_11_20", "map_range_21_40", "map_range_41_70", "map_range_71_500")
    }
    val rangeLabels = remember { listOf("极短震动 (1 - 10 ms)", "短震动 (11 - 20 ms)", "中等震动 (21 - 40 ms)", "较长震动 (41 - 70 ms)", "长震动 (71 - 500 ms)") }
    // 默认值与 Hook 同源（DefaultSettings），否则用户未改动时页面展示与生效值不一致
    val rangeValues = remember {
        rangeKeys.map { key ->
            mutableStateOf(prefs.getString(key, DefaultSettings.defaultString(key, "0")) ?: "0")
        }
    }
    // 正在选择效果的区间下标，非空时弹出效果选择器
    var pickingRange by rememberSaveable { mutableStateOf<Int?>(null) }

    SubScaffold("震动重映射", onBack) {
        SectionCard("总开关") {
            SwitchRow("启用震动重映射", enabled) {
                enabled = it
                PrefsLiveSync.write(context, PREFS_VIBRATOR, "enable_vibrator_remap", it)
            }
        }
        SectionCard("震动强度") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("强度", Modifier.weight(1f))
                Text(
                    when (strength) { 1 -> "弱"; 3 -> "强"; else -> "标准" },
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
            Slider(
                value = strength.toFloat(),
                onValueChange = { strength = it.roundToInt() },
                onValueChangeFinished = {
                    PrefsLiveSync.write(context, PREFS_VIBRATOR, "vibrator_remap_strength", strength)
                },
                valueRange = 1f..3f,
                steps = 1,
            )
        }
        SectionCard("震动效果") {
            rangeKeys.forEachIndexed { index, key ->
                val state = rangeValues[index]
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { pickingRange = index },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(rangeLabels[index], Modifier.weight(1f))
                    Text(
                        effectName(state.value.toIntOrNull() ?: 0),
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }

    // 时长区间的效果选择弹窗（每项可试听）
    pickingRange?.let { index ->
        val key = rangeKeys[index]
        EffectPickerDialog(
            title = rangeLabels[index] + " 触发的效果",
            onSelect = { id ->
                rangeValues[index].value = id.toString()
                PrefsLiveSync.write(context, PREFS_VIBRATOR, key, id.toString())
                pickingRange = null
            },
            onDismiss = { pickingRange = null },
        )
    }
}

/**
 * 预置效果重映射页：开关 + 效果映射列表（效果名 -> 效果名），可增删、试听。
 */
@Composable
fun VibratorEffectRemapScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = context.prefs(PREFS_VIBRATOR_EFFECT)
    var enabled by rememberSaveable { mutableStateOf(prefs.getBoolean("enable_vibrator_effect_remap", false)) }
    val mapList = remember {
        mutableStateListOf<String>().apply {
            prefs.getStringSet("chen_vibrator_effect_map_list", emptySet())?.let { addAll(it.sorted()) }
        }
    }
    var showAdd by rememberSaveable { mutableStateOf(false) }
    // MODIFIED: 添加映射改为效果选择器，记录的是效果 ID（-1 表示未选择）
    var fromId by rememberSaveable { mutableStateOf(-1) }
    var toId by rememberSaveable { mutableStateOf(-1) }
    // 非空时为 "from"/"to"，表示正在为哪一侧选择效果
    var pickingSide by rememberSaveable { mutableStateOf<String?>(null) }

    fun persist() = PrefsLiveSync.write(
        context, PREFS_VIBRATOR_EFFECT, "chen_vibrator_effect_map_list", mapList.toSet()
    )

    SubScaffold("预置效果重映射", onBack) {
        SectionCard("总开关") {
            SwitchRow("启用预置效果重映射", enabled) {
                enabled = it
                PrefsLiveSync.write(context, PREFS_VIBRATOR_EFFECT, "enable_vibrator_effect_remap", it)
            }
        }
        SectionCard("映射列表（原效果 -> 替换为）") {
            if (mapList.isEmpty()) {
                Text("暂无映射，点击下方按钮添加", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            mapList.forEachIndexed { index, item ->
                val parts = item.split(",")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${effectName(parts[0].toIntOrNull() ?: 0)} -> ${parts.getOrNull(1)?.toIntOrNull()?.let { effectName(it) } ?: "?"}",
                        Modifier.weight(1f),
                    )
                    // 试听播放映射后的目标效果
                    TextButton(onClick = {
                        val target = parts.getOrNull(1)?.toIntOrNull() ?: return@TextButton
                        ChenUtils.performVibrateAnyIndex(context, target)
                    }) {
                        Text("试听")
                    }
                    IconButton(onClick = { mapList.removeAt(index); persist() }) {
                        Icon(Icons.Filled.Delete, contentDescription = "删除")
                    }
                }
            }
            OutlinedButton(onClick = { fromId = -1; toId = -1; showAdd = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("添加映射")
            }
        }
    }

    // 添加映射对话框：两侧行内效果选择器
    if (showAdd) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("添加映射") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将系统原本的效果替换为另一个效果，例如：轻点 -> 重敲，即所有轻点触感变成重敲。")
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { pickingSide = "from" },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("原效果", Modifier.weight(1f))
                        Text(
                            if (fromId >= 0) effectName(fromId) else "点击选择",
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { pickingSide = "to" },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("替换为", Modifier.weight(1f))
                        Text(
                            if (toId >= 0) effectName(toId) else "点击选择",
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (fromId >= 0 && toId >= 0 && fromId != toId) {
                        val item = "$fromId,$toId"
                        if (!mapList.contains(item)) {
                            mapList.add(item)
                            persist()
                        }
                    }
                    showAdd = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("取消") } },
        )
    }

    // MODIFIED: 添加映射内的效果选择弹窗（每项可试听）
    if (showAdd && pickingSide != null) {
        EffectPickerDialog(
            title = if (pickingSide == "from") "选择原效果" else "选择替换后的效果",
            onSelect = { id ->
                if (pickingSide == "from") fromId = id else toId = id
                pickingSide = null
            },
            onDismiss = { pickingSide = null },
        )
    }
}

private data class StateField(
    val key: String,
    val label: String,
    val max: Int,
    val min: Int,
    val def: Int,
    val unit: String,
    val signed: Boolean = false,
)

/**
 * 手势条自定义页：跟手开关/行程 + 应用内 / 按下 / 桌面 三态参数。
 */
@Composable
fun HomeHandleCustomScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = context.prefs(PREFS_MAIN)

    fun fields(prefix: String) = listOf(
        StateField("home_handle_setting_transdegree_$prefix", "透明程度 (0-100，越大越透明)", 100, 0, 30, "%"),
        StateField("home_handle_setting_scalex_$prefix", "缩放 X", 200, 0, 100, "%"),
        StateField("home_handle_setting_scaley_$prefix", "缩放 Y", 200, 0, 100, "%"),
        StateField("home_handle_setting_offsetx_$prefix", "水平偏移（负值向左）", 1000, -1000, 0, "px", signed = true),
        // MODIFIED: 垂直偏移允许负数（向上），最小值为 -200；负数行程会在导航栏窗口高度中预留
        StateField("home_handle_setting_offsety_$prefix", "垂直偏移（负值向上）", 50, -200, 0, "px", signed = true),
        StateField("home_handle_setting_duration_alpha_$prefix", "透明程度时长", 3000, 0, 600, "ms"),
        StateField("home_handle_setting_duration_scale_$prefix", "缩放时长", 3000, 0, 600, "ms"),
        StateField("home_handle_setting_duration_xy_$prefix", "位移时长", 3000, 0, 600, "ms"),
    )

    // 与主界面开关保持实时同步（ON_RESUME 回读）
    var follow by prefsSyncedBoolean(prefs, "home_handle_follow_enabled", true)
    var followMax by rememberSaveable { mutableStateOf(prefs.getInt("home_handle_follow_max", 160)) }

    // MODIFIED: 写入后广播，SystemUI 注入进程才能实时预览动画参数；
    //  输入框按字符触发，落盘 + 广播统一去抖 300ms，避免每次按键都做一次跨进程配置同步
    val syncHandler = remember { Handler(Looper.getMainLooper()) }
    // 待落盘值：输入框按字符触发，落盘与广播统一去抖，避免每敲一个字符做一次跨进程配置提交
    val pendingValues = remember { LinkedHashMap<String, Any>(8) }
    val syncRunnable = remember {
        Runnable {
            pendingValues.forEach { (key, value) ->
                PrefsLiveSync.applyValue(context, PREFS_MAIN, key, value)
            }
            pendingValues.clear()
            PrefsLiveSync.notifyChanged(context, PREFS_MAIN)
        }
    }
    fun flushPending() {
        if (pendingValues.isEmpty()) return
        syncHandler.removeCallbacks(syncRunnable)
        syncRunnable.run()
    }
    // 切后台与退出页面都立即 flush：避免被系统回收时丢最后一次编辑，
    // 也避免返回瞬间 ON_RESUME 回读到尚未落盘的旧值
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) flushPending()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            flushPending()
        }
    }
    fun put(key: String, value: Any) {
        pendingValues[key] = value
        syncHandler.removeCallbacks(syncRunnable)
        syncHandler.postDelayed(syncRunnable, 300)
    }

    SubScaffold("手势条自定义", onBack) {
        SectionCard("跟手") {
            SwitchRow("跟随手指移动", follow) {
                follow = it
                put("home_handle_follow_enabled", it)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("跟手行程", Modifier.weight(1f))
                Text("$followMax px", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
            }
            Slider(
                value = followMax.toFloat(),
                onValueChange = { followMax = it.roundToInt() },
                onValueChangeFinished = { put("home_handle_follow_max", followMax) },
                valueRange = 0f..400f,
            )
        }

        StateCard("应用内状态（进入 App 后）", "normal", prefs, ::fields) { k, v -> put(k, v) }
        StateCard("按下状态（手指按住）", "pressed", prefs, ::fields) { k, v -> put(k, v) }
        StateCard("桌面状态（回到桌面）", "home", prefs, ::fields) { k, v -> put(k, v) }
    }
}

@Composable
private fun StateCard(
    title: String,
    prefix: String,
    prefs: SharedPreferences,
    fieldsProvider: (String) -> List<StateField>,
    onPersist: (String, Int) -> Unit,
) {
    val fields = remember { fieldsProvider(prefix) }
    val values = remember {
        fields.map { f -> mutableStateOf((prefs.getInt(f.key, f.def)).toString()) }
    }
    SectionCard(title) {
        fields.forEachIndexed { index, f ->
            val state = values[index]
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IntField(
                    label = "${f.label}  [${f.unit}]",
                    value = state.value,
                    onValueChange = { s ->
                        state.value = s
                        val v = s.toIntOrNull() ?: return@IntField
                        onPersist(f.key, v.coerceIn(f.min, f.max))
                    },
                    allowNegative = f.signed,
                    modifier = Modifier.weight(1f),
                    onCommit = {
                        // 失焦收敛显示值：越界或非法输入回写为真正生效的值
                        val clamped = (state.value.toIntOrNull() ?: prefs.getInt(f.key, f.def))
                            .coerceIn(f.min, f.max)
                        state.value = clamped.toString()
                        onPersist(f.key, clamped)
                    },
                )
            }
        }
    }
}

/**
 * 液态玻璃参数页：拖动过程仅更新本地预览，松手后写入并广播到 SystemUI。
 */
@Composable
fun HomeHandleGlassScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = context.prefs(PREFS_MAIN)

    fun put(key: String, value: Int) {
        // 滑条松手才提交，直接写入并立即广播
        PrefsLiveSync.write(context, PREFS_MAIN, key, value)
    }

    val values = remember {
        GlassSettings.params.associateWith { p -> mutableStateOf(prefs.getInt(p.prefKey, p.def)) }
    }
    var borderEnabled by remember {
        mutableStateOf(prefs.getInt(GlassSettings.KEY_BORDER_ENABLED, 1) != 0)
    }
    val borderStrength = remember {
        mutableStateOf(
            prefs.getInt(
                GlassSettings.KEY_BORDER_STRENGTH, GlassSettings.BORDER_STRENGTH_DEFAULT
            )
        )
    }

    fun resetDefaults() {
        GlassSettings.params.forEach { p ->
            PrefsLiveSync.applyValue(context, PREFS_MAIN, p.prefKey, p.def)
            values[p]?.value = p.def
        }
        PrefsLiveSync.applyValue(context, PREFS_MAIN, GlassSettings.KEY_BORDER_ENABLED, 1)
        PrefsLiveSync.applyValue(
            context, PREFS_MAIN, GlassSettings.KEY_BORDER_STRENGTH, GlassSettings.BORDER_STRENGTH_DEFAULT
        )
        borderEnabled = true
        borderStrength.value = GlassSettings.BORDER_STRENGTH_DEFAULT
        PrefsLiveSync.notifyChanged(context, PREFS_MAIN)
    }

    SubScaffold("液态玻璃参数", onBack) {
        SectionCard("玻璃光学") {
            GlassSettings.params.filter { it.slot >= 0 }.forEach { p ->
                val state = values.getValue(p)
                GlassSlider(
                    param = p,
                    value = state.value,
                    onValueChange = { state.value = it },
                    onCommit = { put(p.prefKey, state.value) },
                )
            }
        }
        SectionCard("柔光玻璃镜面") {
            SwitchRow("启用镜面层（随明暗自适应）", borderEnabled) {
                borderEnabled = it
                put(GlassSettings.KEY_BORDER_ENABLED, if (it) 1 else 0)
            }
            GlassSlider(
                param = GlassSettings.borderStrength,
                value = borderStrength.value,
                onValueChange = { borderStrength.value = it },
                onCommit = { put(GlassSettings.KEY_BORDER_STRENGTH, borderStrength.value) },
            )
            Text(
                text = "顶部镜面高光 + 底部内阴影（光源固定在屏幕上方），圆角端部自然形成短光带；" +
                    "数值为高光不透明度百分比（默认 9），0 关闭，明暗自动插值。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard("背景采样") {
            GlassSettings.params.filter { it.slot < 0 }.forEach { p ->
                val state = values.getValue(p)
                GlassSlider(
                    param = p,
                    value = state.value,
                    onValueChange = { state.value = it },
                    onCommit = { put(p.prefKey, state.value) },
                )
            }
        }
        OutlinedButton(onClick = ::resetDefaults, modifier = Modifier.fillMaxWidth()) {
            Text("恢复默认参数")
        }
    }
}

@Composable
private fun GlassSlider(
    param: GlassSettings.Param,
    value: Int,
    onValueChange: (Int) -> Unit,
    onCommit: () -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(param.label, Modifier.weight(1f))
            Text("$value", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.roundToInt()) },
            onValueChangeFinished = onCommit,
            valueRange = param.min.toFloat()..param.max.toFloat(),
        )
    }
}
