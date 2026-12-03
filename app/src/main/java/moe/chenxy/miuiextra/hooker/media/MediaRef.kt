package moe.chenxy.miuiextra.hooker.media

/**
 * 原始字节来源绑定。
 *
 * 通道 ① 在解码入口命中后把「入参源」与返回位图绑定，导出时优先按原始源取字节；
 * 未绑定时退回「解码位图」降级路径。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
sealed class MediaRef {

    /** 本地文件路径 */
    data class FileRef(val path: String) : MediaRef()

    /** content:// uri */
    data class UriRef(val uri: String) : MediaRef()

    /** http(s) 地址（无法在目标进程内读取，导出时可能失败） */
    data class UrlRef(val url: String) : MediaRef()

    /** 入参字节（decodeByteArray），超过上限时降级为解码位图 */
    data class BytesRef(val bytes: ByteArray, val mime: String) : MediaRef()
}