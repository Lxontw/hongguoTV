// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/**
 * 介面語言切換（預設為台灣正體中文，保留簡體中文選項）。
 */
object UiText {
    @Volatile
    var traditional: Boolean = true

    fun t(trad: String, simp: String): String = if (traditional) trad else simp

    fun contentType(storedValue: String): String = when (storedValue) {
        "comic" -> t("漫劇", "漫剧")
        else -> t("短劇", "短剧")
    }

    fun sourceLabel(storedValue: String, fallback: String): String = when (storedValue) {
        "hongguo" -> t("紅果", "红果")
        "xifan" -> t("稀飯", "稀饭")
        "hema" -> t("河馬", "河马")
        "reelshort" -> t("ReelShort（海外）", "ReelShort（海外）")
        "dramabox" -> t("DramaBox（海外）", "DramaBox（海外）")
        else -> fallback
    }

    fun frameModeLabel(name: String, fallback: String): String = when (name) {
        "FIT" -> t("完整畫面", "完整画面")
        "ZOOM" -> t("等比鋪滿", "等比铺满")
        "FILL" -> t("拉伸鋪滿", "拉伸铺满")
        else -> fallback
    }
}
