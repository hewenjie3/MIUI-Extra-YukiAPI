package moe.chenxy.miuiextra.view.activity.compose

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.channels.Channel
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.chenxy.miuiextra.utils.PrefsLiveSync

private const val PREFS_MAIN = "chen_main_settings"
private const val LIFT_APPS_KEY = "chen_home_handle_lift_apps"
private const val DEFAULT_LIFT_APPS = "com.tencent.mm,com.ss.android.ugc.aweme"

private data class AppEntry(val packageName: String, val label: String)

private fun loadSelected(prefs: SharedPreferences): Set<String> =
    (prefs.getString(LIFT_APPS_KEY, DEFAULT_LIFT_APPS) ?: DEFAULT_LIFT_APPS)
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

private fun saveSelected(context: Context, selected: Set<String>) {
    val prefs = context.getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE)
    prefs.edit().putString(LIFT_APPS_KEY, selected.joinToString(",")).commit()
    PrefsLiveSync.notifyChanged(context, PREFS_MAIN)
}

private fun loadLaunchableApps(context: Context): List<AppEntry> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val infos = pm.queryIntentActivities(intent, 0)
    val seen = HashSet<String>(infos.size)
    val result = ArrayList<AppEntry>(infos.size)
    for (info in infos) {
        val appInfo = info.activityInfo?.applicationInfo ?: continue
        val pkg = appInfo.packageName ?: continue
        if (pkg == context.packageName) continue
        if (!seen.add(pkg)) continue
        val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkg)
        result.add(AppEntry(pkg, label))
    }
    return result.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
}

/**
 * 「应用内抬高」白名单选择页：搜索 + 勾选应用，改动即时同步到 SystemUI。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiftAppPickerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE) }
    // 串行落盘队列：连续勾选时保证写入/广播顺序与点击顺序一致
    val saveQueue = remember { Channel<Set<String>>(Channel.UNLIMITED) }
    LaunchedEffect(Unit) {
        for (selection in saveQueue) {
            withContext(Dispatchers.IO) { saveSelected(context, selection) }
        }
    }
    // 图标异步加载 + 内存缓存，避免列表滚动时在主线程解码图标造成掉帧
    val iconCache = remember { LruCache<String, Bitmap>(64) }
    var selected by remember { mutableStateOf(loadSelected(prefs)) }
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
        loading = false
    }

    fun toggle(pkg: String) {
        val next = if (pkg in selected) selected - pkg else selected + pkg
        selected = next
        // 落盘与广播放在 IO，避免 checkbox 点击时主线程同步写文件卡顿
        saveQueue.trySend(next)
    }

    // 已勾选应用置顶，其余按名称排序
    val filtered = remember(apps, query, selected) {
        val base = if (query.isBlank()) {
            apps
        } else {
            apps.filter {
                it.label.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
            }
        }
        base.sortedWith(
            compareByDescending<AppEntry> { it.packageName in selected }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("应用内抬高", fontWeight = FontWeight.SemiBold) },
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
                .fillMaxSize()
                .navigationBarsPadding(),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text("搜索应用名称或包名") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
            )
            Text(
                text = "选中的应用在沉浸模式下保留系统原始占位，避免底栏按钮被遮挡、长按落进手势区；" +
                    "未选中的应用保持沉浸透明。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            when {
                loading -> {
                    Text(
                        text = "正在加载应用列表…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                filtered.isEmpty() -> {
                    Text(
                        text = "没有匹配的应用",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                else -> {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(items = filtered, key = { it.packageName }) { entry ->
                            AppRow(
                                context = context,
                                entry = entry,
                                checked = entry.packageName in selected,
                                iconCache = iconCache,
                                onToggle = { toggle(entry.packageName) },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRow(
    context: Context,
    entry: AppEntry,
    checked: Boolean,
    iconCache: LruCache<String, Bitmap>,
    onToggle: () -> Unit,
) {
    var icon by remember(entry.packageName) { mutableStateOf(iconCache.get(entry.packageName)) }
    LaunchedEffect(entry.packageName) {
        if (icon == null) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    context.packageManager.getApplicationIcon(entry.packageName).toBitmap(96, 96)
                }.getOrNull()
            }
            if (loaded != null) {
                iconCache.put(entry.packageName, loaded)
                icon = loaded
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val bitmap = icon
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.size(40.dp),
            )
        } else {
            Spacer(Modifier.size(40.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(entry.label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = entry.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = { onToggle() })
    }
}
