package moe.chenxy.miuiextra.ui.compose

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import moe.chenxy.miuiextra.R
import moe.chenxy.miuiextra.anydoor.AnyDoorMediaItem

/**
 * 任意门浮层内容：底图 + 遮罩 + 3 列候选网格 + 单图预览。
 *
 * 抓屏完成前由调用方保持不显示（避免浮层自身进入截图）；网格数据全部来自桥接缓存，
 * 不在此处访问目标进程，因此目标应用冻结后仍可展示。
 *
 * @author Art_Chen
 * @since 2026-12-03
 */
@Composable
fun AnyDoorOverlayScreen(
    screenshot: Bitmap?,
    items: List<AnyDoorMediaItem>,
    previews: Map<String, ByteArray>,
    loading: Boolean,
    showTargetHint: Boolean,
    onClose: () -> Unit,
    onSave: (AnyDoorMediaItem) -> Unit,
    onShare: (AnyDoorMediaItem, Boolean) -> Unit,
) {
    var previewCell by remember { mutableStateOf<Cell?>(null) }
    val cells = remember(items, previews) { buildCells(items, previews) }

    Box(Modifier.fillMaxSize()) {
        // 抓屏底图：失败时保持透明，仅展示网格
        if (screenshot != null) {
            Image(
                bitmap = remember(screenshot) { screenshot.asImageBitmap() },
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(Color(0xF21A1A1A), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.anydoor_title),
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClose) {
                    Icon(Icons.Filled.Close, contentDescription = null, tint = Color.White)
                }
            }

            when {
                cells.isNotEmpty() -> LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(cells, key = { it.item.id }) { cell ->
                        AnyDoorThumbnail(cell = cell, onClick = { previewCell = cell })
                    }
                }

                loading -> Text(
                    text = stringResource(R.string.anydoor_loading),
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 14.sp,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                    textAlign = TextAlign.Center,
                )

                else -> Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // 抓屏失败（多为 FLAG_SECURE 应用）且无候选时，明确告知禁止截屏，避免误判为功能异常
                    Text(
                        text = stringResource(
                            if (screenshot == null) R.string.anydoor_secure_blocked else R.string.anydoor_list_empty,
                        ),
                        color = Color.White,
                        fontSize = 15.sp,
                    )
                    if (showTargetHint) {
                        Text(
                            text = stringResource(R.string.anydoor_only_screenshot_hint),
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.padding(bottom = 12.dp))
        }

        previewCell?.let { cell ->
            AnyDoorPreview(
                cell = cell,
                onDismiss = { previewCell = null },
                onSave = { onSave(cell.item) },
                onShare = { asFile -> onShare(cell.item, asFile) },
            )
        }
    }
}

@Composable
private fun AnyDoorThumbnail(cell: Cell, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .clickable(onClick = onClick),
    ) {
        Image(
            bitmap = remember(cell) { cell.bitmap.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Text(
            text = stringResource(AnyDoorMediaItem.originLabelRes(cell.item.origin)),
            color = Color.White,
            fontSize = 10.sp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                .padding(horizontal = 5.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun AnyDoorPreview(
    cell: Cell,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onShare: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = remember(cell) { cell.bitmap.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().padding(16.dp),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(AnyDoorMediaItem.originLabelRes(cell.item.origin)) +
                    "  ${cell.item.width}x${cell.item.height}",
                color = Color.White,
                fontSize = 12.sp,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            Row(
                modifier = Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(onClick = onSave) {
                    Text(stringResource(R.string.anydoor_action_save))
                }
                // 原始文件才提供「以文件分享」：解码位图 / 渲染图没有原始字节可保留
                if (cell.item.origin == AnyDoorMediaItem.ORIGIN_ORIGINAL_FILE) {
                    Button(onClick = { onShare(true) }) {
                        Text(stringResource(R.string.anydoor_share_as_file))
                    }
                }
                Button(onClick = { onShare(false) }) {
                    Text(stringResource(R.string.anydoor_share))
                }
            }
        }
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
        ) {
            Icon(Icons.Filled.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
        }
    }
}

private class Cell(val item: AnyDoorMediaItem, val bitmap: Bitmap)

/**
 * 组装网格单元：按屏幕位置排序、丢弃无缩略图 / 纯色占位图 / 内容重复项，最多 [MAX_GRID_ITEMS] 项。
 *
 * 通道③ 重绘会把加载中的占位 View 也渲染出来，直接展示会让用户看到成排空白方块；
 * 这里按缩略图像素方差与内容哈希做一次廉价清洗。
 */
private fun buildCells(items: List<AnyDoorMediaItem>, previews: Map<String, ByteArray>): List<Cell> {
    val seen = HashSet<Int>()
    val cells = ArrayList<Cell>(MAX_GRID_ITEMS)
    items.asSequence()
        .filter { it.right > it.left && it.bottom > it.top }
        .sortedWith(compareBy({ it.top }, { it.left }))
        .forEach { item ->
            if (cells.size >= MAX_GRID_ITEMS) return@forEach
            val bytes = previews[item.id] ?: return@forEach
            val bitmap = decodeThumbnail(bytes) ?: return@forEach
            if (isBlank(bitmap)) return@forEach
            if (!seen.add(bytes.contentHashCode())) return@forEach
            cells += Cell(item, bitmap)
        }
    return cells
}

/** 缩略图已是 256px 编码结果，直接按 RGB_565 解码即可，避免逐帧采样开销 */
private fun decodeThumbnail(bytes: ByteArray): Bitmap? = runCatching {
    val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}.getOrNull()

/** 抽样 8×8 像素判断是否近似纯色（全透明 / 纯白 / 纯黑占位图） */
private fun isBlank(bitmap: Bitmap): Boolean = runCatching {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return true
    val stepX = (width / 8).coerceAtLeast(1)
    val stepY = (height / 8).coerceAtLeast(1)
    var min = Int.MAX_VALUE
    var max = Int.MIN_VALUE
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            val color = bitmap.getPixel(x, y)
            val sum = (color and 0xFF) + ((color shr 8) and 0xFF) + ((color shr 16) and 0xFF)
            if (sum < min) min = sum
            if (sum > max) max = sum
            x += stepX
        }
        y += stepY
    }
    max - min < 24
}.getOrDefault(true)

private const val MAX_GRID_ITEMS = 12