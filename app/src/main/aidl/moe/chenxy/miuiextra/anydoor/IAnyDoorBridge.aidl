package moe.chenxy.miuiextra.anydoor;

import android.os.ParcelFileDescriptor;
import moe.chenxy.miuiextra.anydoor.IAnyDoorMediaProvider;

/**
 * 模块 App 导出的任意门桥接服务接口。
 *
 * 调用方仅允许 SystemUI（抓屏）与 anydoor_target_list 内的应用（媒体注册）；
 * 服务实现侧用「安装级 token + Binder.getCallingUid() 包名」双重校验，拒绝其余调用。
 */
interface IAnyDoorBridge {

    /**
     * 目标进程注册媒体提供者（仅保底路径，正常走推送）。
     *
     * sessionAt 为触发本次重绑的握手会话时刻，0 表示模块重启后的被动重连；
     * 模块只把带会话时刻的注册视为当前页面，避免后台应用抢占快照。
     */
    oneway void registerMediaProvider(String token, IAnyDoorMediaProvider provider, long sessionAt);

    /**
     * 目标进程失焦时推送一次候选清单（JSON 字符串）。
     */
    oneway void pushSnapshot(String token, String json);

    /**
     * 目标进程失焦时推送单个候选的预览图（JPEG/PNG 字节）。
     *
     * 必须同步调用：oneway 事务共用进程级 async 空间（约 1MB），一次推送十余张图会
     * 在发送端被静默丢弃，模块侧只收到清单却没有字节。同步事务逐个交付并天然限速。
     */
    void pushPreview(String token, String id, in byte[] data);

    /**
     * 目标进程失焦时推送单个候选的可导出完整字节，供模块 App 保存/分享（同步原因同上）。
     */
    void pushMedia(String token, String id, in byte[] data);

    /**
     * 一次推送结束（清单、缩略图、字节均已完成），模块侧据此把该应用快照置为当前。
     *
     * 与 pushSnapshot 分开是因为预览与字节是逐条追加的：只有收尾信号到达时快照才完整，
     * 提前发布会出现空缩略图，且会被后续后台应用的回查结果顶掉。
     */
    void pushComplete(String token);

    /**
     * SystemUI / system_server 抓屏完成后回传位图文件描述符。
     */
    void submitScreenshot(String token, int width, int height, in ParcelFileDescriptor pfd);

    /**
     * 请求目标进程对指定 View 执行重绘，结果缓存到模块 App 供预览。
     */
    void requestRender(String token, in List<String> ids);

    /**
     * 打开指定媒体的完整字节流（PFD），供模块 App 直接导出，规避 Binder 1MB 限制。
     */
    ParcelFileDescriptor openMedia(String token, String id);
}