/*
 * Ported from Poki — https://github.com/poki/poki, commit 1d27f306
 *   Original: native/ios-app/Shared/KnownApps.swift
 *   AGPL-3.0. Only the logic and the data were ported (see NOTICE): the Swift source was rewritten in Kotlin, and
 *   only the mainland-China app names were taken.
 *
 * Changes from upstream:
 *  - **iOS bundle ids are not used.** They identify nothing on Android; every package below is the Android one,
 *    checked against the bundled knowledge base where that already had it.
 *  - icons, bundle-id aliases and App Store identifiers were dropped: none of them mean anything here.
 *  - the traditional-Chinese names are kept as aliases rather than separate fields, because a phone the owner
 *    typed 小紅書 into is still talking about 小红书.
 *
 * This exists because the knowledge base only carries apps it has a guide for (36). A person names an app in
 * their own words far more often than they say a package id, and the planner used to have to invent one.
 */
package dev.pocketagent.agent.knowledge

/** One app known by the names people actually say. */
data class KnownApp(
    val pkg: String,
    /** Every name that means this app, each once: English, simplified, traditional and the common short forms. */
    val names: List<String>,
)

/**
 * App names → Android packages, for apps the bundled knowledge base does not cover.
 *
 * Deliberately small and explicit. A guessed package would resolve to an app the owner does not have, and the
 * failure surfaces as "could not open" on a task that was perfectly clear to the person who asked.
 */
object KnownApps {

    val all: List<KnownApp> = listOf(
        KnownApp(
            "com.android.settings",
            listOf("设置", "設定", "系统设置", "系統設定", "手机设置", "手機設定", "Settings", "Android Settings"),
        ),
        KnownApp("com.tencent.mm", listOf("微信", "WeChat")),
        KnownApp("com.xunmeng.pinduoduo", listOf("拼多多", "Pinduoduo", "PDD")),
        KnownApp("com.jingdong.app.mall", listOf("京东", "京東", "京东商城", "京東商城", "JD", "JD.com")),
        KnownApp("me.ele", listOf("饿了么", "餓了麼", "Ele.me", "Eleme", "淘宝闪购", "淘寶閃購")),
        KnownApp("com.autonavi.minimap", listOf("高德地图", "高德地圖", "高德", "Amap", "Amap Maps")),
        KnownApp("com.baidu.BaiduMap", listOf("百度地图", "百度地圖", "Baidu Maps")),
        KnownApp("com.sdu.didi.psnger", listOf("滴滴出行", "滴滴", "DiDi", "Didi")),
        KnownApp(
            "com.MobileTicket",
            listOf("铁路12306", "鐵路12306", "中国铁路12306", "中國鐵路12306", "12306", "Railway 12306", "Railway12306"),
        ),
        KnownApp("ctrip.android.view", listOf("携程旅行", "攜程旅行", "携程", "攜程", "Trip.com", "Ctrip")),
        KnownApp("com.netease.cloudmusic", listOf("网易云音乐", "網易雲音樂", "网易云", "網易雲",
            "NetEase Cloud Music")),
        KnownApp("com.alibaba.android.rimet", listOf("钉钉", "釘釘", "DingTalk")),
        KnownApp("com.tencent.wework", listOf("企业微信", "企業微信", "WeCom", "WeChat Work")),
        KnownApp("com.tencent.qqlive", listOf("腾讯视频", "騰訊視頻", "Tencent Video")),
        KnownApp("com.qiyi.video", listOf("爱奇艺", "愛奇藝", "iQIYI", "iQiyi")),
    )

    /**
     * The package for a name, or null.
     *
     * Exact, case-insensitive, whitespace-insensitive. Not fuzzy: "微信" must never resolve to 企业微信, and a
     * near-miss here opens the wrong app and looks like the task worked.
     */
    fun packageFor(name: String): String? {
        val q = key(name)
        if (q.isEmpty()) return null
        return all.firstOrNull { app -> app.names.any { key(it) == q } }?.pkg
    }

    /** Every known name, for diagnostics and for a test that wants to assert uniqueness. */
    fun names(): List<Pair<String, String>> = all.flatMap { app -> app.names.map { it to app.pkg } }

    /** Whitespace and case do not distinguish two apps; nothing else is normalised. */
    private fun key(s: String) = s.filterNot(Char::isWhitespace).lowercase()
}
