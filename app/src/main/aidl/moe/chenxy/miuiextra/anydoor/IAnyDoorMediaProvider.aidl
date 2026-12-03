package moe.chenxy.miuiextra.anydoor;

import android.os.ParcelFileDescriptor;

/**
 * 目标应用进程内实现的媒体提供者，由注入侧的 Hook 注册到模块 App 的桥接服务。
 *
 * 全部方法在目标进程的 Binder 线程被调用，实现方需自行保证线程安全。
 */
interface IAnyDoorMediaProvider {

    /**
     * 返回当前进程内可提取的媒体元数据，JSON 数组（字段见 AnyDoorMediaItem）。
     */
    String listMedia();

    /**
     * 返回指定媒体的缩略图字节，最长边不超过 maxSide（约 256px）。
     */
    byte[] fetchPreview(String id, int maxSide);

    /**
     * 打开指定媒体的完整字节流：以 PFD 交付，规避 Binder 1MB 事务上限。
     */
    ParcelFileDescriptor fetchBytes(String id);

    /**
     * 对指定 View 执行一次绘制并返回图片字节（最长边不超过 maxSide）。
     */
    byte[] renderView(String id, int maxSide);

    /**
     * 释放当前进程内持有的候选缓存。
     */
    void release();
}