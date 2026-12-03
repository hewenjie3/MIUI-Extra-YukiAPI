package moe.chenxy.miuiextra.ui.compose

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.util.ChenUtils
import kotlin.math.roundToInt

private const val PREFS_MAIN = "chen_main_settings"

/** Vector CLI 绝对路径：su 环境 PATH 可能不含 /data/adb/lspd */
private const val VECTOR_CLI = "/data/adb/lspd/cli"

/** vector-cli 的 scope 子命令必须先给出模块包名，再给出应用包名 */
private const val MODULE_PACKAGE = "moe.chenxy.miuiextra"

/** 原生支持保存原图 / 本身即图片容器的应用：从目标选择列表中排除并说明原因 */
private val NATIVE_SAVE_APPS = linkedMapOf(
    "com.tencent.mm" to "微信",
    "com.tencent.mobileqq" to "QQ",
    "com.zhihu.android" to "知乎",
    "com.sina.weibo" to "微博",
    "com.miui.gallery" to "相册",
    "com.google.android.apps.photos" to "Google 相册",
)

private data class PickerApp(val packageName: String, val label: String)

private fun loadPickerApps(context: android.content.Context): List<PickerApp> {
    val pm = context.packageManager
    val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
        .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(intent, 0)
        .mapNotNull { it.activityInfo?.applicationInfo }
        .filter { it.packageName != context.packageName && it.packageName !in NATIVE_SAVE_APPS }
        .distinctBy { it.packageName }
        .map { info ->
            PickerApp(info.packageName, runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName))
        }
        .sortedBy { it.label }
}

/**
 * 任意门设置：总开关、默认行为、最小边长与目标应用管理。
 *
 * 目标应用增删即时写入 prefs 并执行 Vector CLI 作用域命令；
 * su 不可用或命令失败时弹出可复制的完整命令，不静默失败。
 *
 * @author Art_Chen
 * @since 2026-12-03
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnyDoorSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_MAIN, android.content.Context.MODE_PRIVATE) }
    var showPicker by remember { mutableStateOf(false) }
    var failureCommand by remember { mutableStateOf<String?>(null) }

    if (showPicker) {
        AnyDoorAppPicker(
            onBack = { showPicker = false },
            onScopeFailure = { failureCommand = it },
        )
    } else {
        AnyDoorSettingsContent(
            onBack = onBack,
            onPickApps = { showPicker = true },
            onScopeFailure = { failureCommand = it },
        )
    }

    failureCommand?.let { command ->
        AlertDialog(
            onDismissRequest = { failureCommand = null },
            title = { Text("作用域命令执行失败") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("su 不可用或命令执行失败，请手动在 root shell 中执行：")
                    Text(
                        text = command,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("command", command))
                    Toast.makeText(context, "命令已复制", Toast.LENGTH_SHORT).show()
                    failureCommand = null
                }) { Text("复制并关闭") }
            },
            dismissButton = {
                TextButton(onClick = { failureCommand = null }) { Text("关闭") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnyDoorSettingsContent(
    onBack: () -> Unit,
    onPickApps: () -> Unit,
    onScopeFailure: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_MAIN, android.content.Context.MODE_PRIVATE) }
    var enabled by prefsSyncedBoolean(prefs, AnyDoorSettings.KEY_ENABLED, AnyDoorSettings.DEFAULT_ENABLED)
    var action by prefsSyncedInt(prefs, AnyDoorSettings.KEY_DEFAULT_ACTION, AnyDoorSettings.DEFAULT_ACTION)
    var minSize by prefsSyncedInt(prefs, AnyDoorSettings.KEY_MIN_SIZE_PX, AnyDoorSettings.DEFAULT_MIN_SIZE_PX)
    var targets by remember { mutableStateOf(AnyDoorSettings.targetPackages(context)) }

    fun removeTarget(packageName: String) {
        val next = targets - packageName
        targets = next
        AnyDoorSettings.setTargetPackages(context, next)
        Thread({
            val command = "$VECTOR_CLI scope rm $MODULE_PACKAGE $packageName"
            if (!ChenUtils.execShell(command)) {
                (context as? android.app.Activity)?.runOnUiThread { onScopeFailure(command) }
            }
        }, "anydoor-scope").start()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("任意门", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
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
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("启用任意门", modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it
                    AnyDoorSettings.setEnabled(context, it)
                })
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("默认行为", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        AnyDoorSettings.ACTION_PREVIEW to "预览",
                        AnyDoorSettings.ACTION_SAVE to "保存",
                        AnyDoorSettings.ACTION_SHARE to "分享",
                    ).forEach { (value, label) ->
                        FilterChip(
                            selected = action == value,
                            onClick = {
                                action = value
                                AnyDoorSettings.setDefaultAction(context, value)
                            },
                            label = { Text(label) },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("最小图片边长", modifier = Modifier.weight(1f))
                    Text("${minSize}px", color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = minSize.toFloat(),
                    onValueChange = { minSize = (it / 10).roundToInt() * 10 },
                    onValueChangeFinished = { AnyDoorSettings.setMinSizePx(context, minSize) },
                    valueRange = 50f..600f,
                    steps = 10,
                )
                Text(
                    "宽或高低于该值的图片会被过滤，避免图标混入列表。默认 150px。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("目标应用", style = MaterialTheme.typography.labelLarge)
                if (targets.isEmpty()) {
                    Text("未添加目标应用，当前仅能整屏截图。", style = MaterialTheme.typography.bodySmall)
                } else {
                    targets.sorted().forEach { pkg ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(pkg, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            IconButton(onClick = { removeTarget(pkg) }) {
                                Icon(Icons.Filled.Close, contentDescription = "移除")
                            }
                        }
                    }
                }
                OutlinedButton(onClick = onPickApps, modifier = Modifier.fillMaxWidth()) {
                    Text("选择目标应用")
                }
            }

            Text(
                "已过滤：" + NATIVE_SAVE_APPS.values.joinToString("、") + "（原生支持保存原图或本身即图片容器）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("使用说明", style = MaterialTheme.typography.labelLarge)
                Text(
                    "1. 在快捷设置面板中添加「任意门」磁贴。\n" +
                        "2. 添加目标应用后需强制停止该应用再打开，注入才会生效。\n" +
                        "3. 在目标应用页面点击磁贴即可提取当前页面图片。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "严禁把 media / externalstorage / downloads 的 provider 进程加入作用域，会导致注入框架崩溃。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.width(1.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnyDoorAppPicker(
    onBack: () -> Unit,
    onScopeFailure: (String) -> Unit,
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<PickerApp>>(emptyList()) }
    var selected by remember { mutableStateOf(AnyDoorSettings.targetPackages(context)) }
    var query by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { loadPickerApps(context) }
    }

    fun toggle(packageName: String) {
        val adding = packageName !in selected
        val next = if (adding) selected + packageName else selected - packageName
        selected = next
        AnyDoorSettings.setTargetPackages(context, next)
        Thread({
            val command = "$VECTOR_CLI scope ${if (adding) "add" else "rm"} $MODULE_PACKAGE $packageName"
            val ok = ChenUtils.execShell(command)
            (context as? android.app.Activity)?.runOnUiThread {
                if (ok) {
                    Toast.makeText(context, "已更新作用域，请强制停止该应用后重开", Toast.LENGTH_SHORT).show()
                } else {
                    onScopeFailure(command)
                }
            }
        }, "anydoor-scope").start()
    }

    val filtered = remember(apps, query) {
        if (query.isBlank()) apps else apps.filter {
            it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("选择目标应用", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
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
                .navigationBarsPadding(),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                placeholder = { Text("搜索应用") },
            )
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(filtered, key = { it.packageName }) { app ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = app.packageName in selected,
                            onCheckedChange = { toggle(app.packageName) },
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}