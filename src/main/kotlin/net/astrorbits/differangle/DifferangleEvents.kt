package net.astrorbits.differangle

import net.astrorbits.differangle.world.ScreenBlockEntity
import net.astrorbits.differangle.media.LivePacket
import net.fabricmc.fabric.api.event.Event
import net.fabricmc.fabric.api.event.EventFactory
import net.minecraft.server.level.ServerLevel

/**
 * 屏幕状态变化的服务端通知。
 *
 * 在服务端主线程回调。绑定音箱、更换媒体和播放进度被服务端改写时都会触发。
 */
object DifferangleEvents {
    /** 服务端主线程只发布主播上传的完整帧和结束包。数组只读，允许异步保存。 */
    fun interface LiveFrame {
        fun onFrame(level: ServerLevel, frame: LivePacket)
    }

    val LIVE_FRAME: Event<LiveFrame> = EventFactory.createArrayBacked(LiveFrame::class.java) { listeners ->
        LiveFrame { level, frame -> for (listener in listeners) listener.onFrame(level, frame) }
    }

    fun interface MediaChanged {
        fun onChanged(level: ServerLevel, screen: ScreenBlockEntity)
    }

    val MEDIA_CHANGED: Event<MediaChanged> = EventFactory.createArrayBacked(MediaChanged::class.java) { listeners ->
        MediaChanged { level, screen ->
            for (listener in listeners) listener.onChanged(level, screen)
        }
    }

    internal fun publish(level: ServerLevel, screen: ScreenBlockEntity) {
        MEDIA_CHANGED.invoker().onChanged(level, screen)
    }
}
