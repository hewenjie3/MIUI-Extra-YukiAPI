package moe.chenxy.miuiextra.anydoor

import moe.chenxy.miuiextra.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * 任意门候选媒体的元数据。
 *
 * 跨进程以 JSON 传输（[toJson] / [listFromJson]），避免为 AIDL 额外维护 Parcelable 样板；
 * 候选数量被限制在几十条量级，JSON 序列化开销可忽略。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
data class AnyDoorMediaItem(
    /** 目标进程内唯一 id，用于回取缩略图 / 原始字节 / 重绘结果 */
    val id: String,
    /** 来源分级，见 [ORIGIN_ORIGINAL_FILE] / [ORIGIN_DECODED_BITMAP] / [ORIGIN_RENDER] */
    val origin: Int,
    val width: Int,
    val height: Int,
    /** 真实 MIME，未知时为空串 */
    val mime: String = "",
    /** 原始文件路径（来源为原始文件且为本地文件时存在） */
    val path: String? = null,
    /** 原始文件 content:// uri */
    val uri: String? = null,
    /** 原始文件 http(s) 地址 */
    val url: String? = null,
    /** 屏幕位置（像素），用于按位置排序与可见性过滤 */
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    /** 原始字节大小，未知为 -1 */
    val sizeBytes: Long = -1L,
    /** 附加标注（动图首帧等），无则为 null */
    val label: String? = null,
) {

    companion object {
        /** 通道 ① 绑定成功，可导出原始字节 */
        const val ORIGIN_ORIGINAL_FILE = 0

        /** 仅解码位图，导出为无损 PNG */
        const val ORIGIN_DECODED_BITMAP = 1

        /** 视图重绘结果，导出为渲染尺寸 PNG */
        const val ORIGIN_RENDER = 2

        /** 来源标签对应的字符串资源 */
        fun originLabelRes(origin: Int): Int = when (origin) {
            ORIGIN_ORIGINAL_FILE -> R.string.anydoor_origin_original
            ORIGIN_RENDER -> R.string.anydoor_origin_render
            else -> R.string.anydoor_origin_decoded
        }

        fun toJson(items: List<AnyDoorMediaItem>): String {
            val array = JSONArray()
            items.forEach { item ->
                val obj = JSONObject()
                obj.put("id", item.id)
                obj.put("origin", item.origin)
                obj.put("width", item.width)
                obj.put("height", item.height)
                obj.put("mime", item.mime)
                obj.put("left", item.left)
                obj.put("top", item.top)
                obj.put("right", item.right)
                obj.put("bottom", item.bottom)
                obj.put("sizeBytes", item.sizeBytes)
                putOptional(obj, "path", item.path)
                putOptional(obj, "uri", item.uri)
                putOptional(obj, "url", item.url)
                putOptional(obj, "label", item.label)
                array.put(obj)
            }
            return array.toString()
        }

        fun listFromJson(json: String?): List<AnyDoorMediaItem> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val array = JSONArray(json)
                ArrayList<AnyDoorMediaItem>(array.length()).apply {
                    for (index in 0 until array.length()) {
                        val obj = array.getJSONObject(index)
                        add(
                            AnyDoorMediaItem(
                                id = obj.optString("id"),
                                origin = obj.optInt("origin", ORIGIN_DECODED_BITMAP),
                                width = obj.optInt("width", 0),
                                height = obj.optInt("height", 0),
                                mime = obj.optString("mime"),
                                path = optOptional(obj, "path"),
                                uri = optOptional(obj, "uri"),
                                url = optOptional(obj, "url"),
                                left = obj.optInt("left", 0),
                                top = obj.optInt("top", 0),
                                right = obj.optInt("right", 0),
                                bottom = obj.optInt("bottom", 0),
                                sizeBytes = obj.optLong("sizeBytes", -1L),
                                label = optOptional(obj, "label"),
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }

        private fun putOptional(obj: JSONObject, key: String, value: String?) {
            if (value != null) obj.put(key, value)
        }

        private fun optOptional(obj: JSONObject, key: String): String? =
            if (obj.isNull(key)) null else obj.optString(key).takeIf { it.isNotEmpty() }
    }
}