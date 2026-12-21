package dev.tc191.spw.lyricsbridge

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.WorkshopApi

class MainPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {
    override fun start() {
        LyricsBridge.start()
        WorkshopApi.ui.toast("Noctalia 歌词桥已启用", WorkshopApi.Ui.ToastType.Success)
    }

    override fun stop() {
        LyricsBridge.stop()
        WorkshopApi.ui.toast("Noctalia 歌词桥已停用", WorkshopApi.Ui.ToastType.Warning)
    }
}
