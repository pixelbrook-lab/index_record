package com.melonhu.indexrecord.ui.theme

import androidx.compose.ui.graphics.Color

val IndexWhite = Color(0xFFFDFDFD)
val IndexBlue = Color(0xFF87CEEB)
val IndexGold = Color(0xFFD4AF37)
val IndexDarkBlue = Color(0xFF4682B4)
val IndexPink = Color(0xFFFFB6C1)

val Purple80 = Color(0xFFD0BCFF)
val PurpleGrey80 = Color(0xFFCCC2DC)
val Pink80 = Color(0xFFEFB8C8)

val Purple40 = Color(0xFF6650a4)
val PurpleGrey40 = Color(0xFF625b71)
val Pink40 = Color(0xFF7d5260)

// --- 平台品牌主色与延伸色 ---

// 豆瓣绿
val DoubanGreen = Color(0xFF2E963D)
val DoubanGreenLightContainer = Color(0xFFE8F5E9)
val DoubanGreenLightText = Color(0xFF1B5E20)
val DoubanGreenDarkContainer = Color(0xFF14301B)
val DoubanGreenDarkText = Color(0xFF74C682)

// 知乎蓝
val ZhihuBlue = Color(0xFF0084FF)
val ZhihuBlueLightContainer = Color(0xFFE8F3FF)
val ZhihuBlueLightText = Color(0xFF0066CC)
val ZhihuBlueDarkContainer = Color(0xFF102842)
val ZhihuBlueDarkText = Color(0xFF70B8FF)

// 贴吧蓝紫
val TiebaBlue = Color(0xFF4E6EF2)
val TiebaLightContainer = Color(0xFFEDF1FF)
val TiebaLightText = Color(0xFF3050D6)
val TiebaDarkContainer = Color(0xFF15224D)
val TiebaDarkText = Color(0xFF8AA3FF)

val WeiboOrange = Color(0xFFE96B10)

val RedditOrange = Color(0xFFFF4500)
val RedditLightContainer = Color(0xFFFFEDE5)
val RedditLightText = Color(0xFFA92E00)
val RedditDarkContainer = Color(0xFF3C1D12)
val RedditDarkText = Color(0xFFFFAB87)

// 𝕏 黑
val XBlack = Color(0xFF000000)
val XLightContainer = Color(0xFFF0F0F0)
val XLightText = Color(0xFF0F1419)
val XDarkContainer = Color(0xFF242628)
val XDarkText = Color(0xFFE7E9EA)

// 酷安绿
val CoolapkGreen = Color(0xFF0FB066)
val CoolapkLightContainer = Color(0xFFE8F8F0)
val CoolapkLightText = Color(0xFF0A6E3F)
val CoolapkDarkContainer = Color(0xFF143826)
val CoolapkDarkText = Color(0xFF7AE0AA)

// 虎扑红
val HupuRed = Color(0xFFC60100)
val HupuRedLightContainer = Color(0xFFFFEBEE)
val HupuRedLightText = Color(0xFFB71C1C)
val HupuRedDarkContainer = Color(0xFF3A1012)
val HupuRedDarkText = Color(0xFFFF8A85)

// 小黑盒深灰
val XiaoheiheDark = Color(0xFF383C3F)
val XiaoheiheLightContainer = Color(0xFFEBECEE)
val XiaoheiheLightText = Color(0xFF202326)
val XiaoheiheDarkContainer = Color(0xFF232628)
val XiaoheiheDarkText = Color(0xFFDCDFE2)

// NGA 琥珀棕
val NgaAmber = Color(0xFFB4691E)
val NgaLightContainer = Color(0xFFFFF3E0)
val NgaLightText = Color(0xFF7A440F)
val NgaDarkContainer = Color(0xFF3B2611)
val NgaDarkText = Color(0xFFFFCA8A)

// B 站粉
val BilibiliPink = Color(0xFFFB7299)
private val BilibiliLightContainer = Color(0xFFFFEDF3)
private val BilibiliLightText = Color(0xFF97284D)
private val BilibiliDarkContainer = Color(0xFF3B1D29)
private val BilibiliDarkText = Color(0xFFFF9FBB)

// 网易云音乐红
val NeteaseRed = Color(0xFFEC4141)
private val NeteaseLightContainer = Color(0xFFFFECEC)
private val NeteaseLightText = Color(0xFFA81D1D)
private val NeteaseDarkContainer = Color(0xFF3E1818)
private val NeteaseDarkText = Color(0xFFFF9B9B)

// 小红书红
val XiaohongshuRed = Color(0xFFFF2442)
private val XiaohongshuLightContainer = Color(0xFFFFEBEF)
private val XiaohongshuLightText = Color(0xFFB7122B)
private val XiaohongshuDarkContainer = Color(0xFF3E141D)
private val XiaohongshuDarkText = Color(0xFFFF8FA0)

// Stage1st 青绿
val Stage1stTeal = Color(0xFF2D7A67)
private val Stage1stLightContainer = Color(0xFFE6F4F0)
private val Stage1stLightText = Color(0xFF195748)
private val Stage1stDarkContainer = Color(0xFF13332B)
private val Stage1stDarkText = Color(0xFF7FD1BC)

data class PlatformThemeColor(
    val brand: Color,
    val container: Color,
    val text: Color
)

fun getPlatformBrandColor(platform: String): Color? {
    return when (platform.lowercase()) {
        "zhihu", "com.zhihu.android", "com.github.zly2006.zhplus", "com.github.zly2006.zhplus.lite" -> ZhihuBlue
        "douban", "com.douban.frodo" -> DoubanGreen
        "tieba", "com.baidu.tieba", "com.huanchengfly.tieba.post" -> TiebaBlue
        "weibo", "com.sina.weibo", "com.weico.international" -> WeiboOrange
        "twitter", "x", "com.twitter.android", "threads", "com.instagram.barcelona" -> XBlack
        "reddit", "com.reddit.frontpage" -> RedditOrange
        "coolapk", "com.coolapk.market" -> CoolapkGreen
        "hupu", "com.hupu.games" -> HupuRed
        "xiaoheihe", "com.max.xiaoheihe" -> XiaoheiheDark
        "bluesky", "xyz.blueskyweb.app" -> ZhihuBlue
        "nga", "gov.pianzong.androidnga" -> NgaAmber
        "bilibili", "tv.danmaku.bili", "com.bilibili.app.in" -> BilibiliPink
        "netease", "com.netease.cloudmusic" -> NeteaseRed
        "xiaohongshu", "com.xingin.xhs" -> XiaohongshuRed
        "stage1st", "me.ykrank.s1next" -> Stage1stTeal
        else -> null
    }
}

fun getPlatformThemeColor(platform: String, isDark: Boolean): PlatformThemeColor {
    return when (platform.lowercase()) {
        "zhihu", "com.zhihu.android", "com.github.zly2006.zhplus", "com.github.zly2006.zhplus.lite",
        "bluesky", "xyz.blueskyweb.app" -> if (isDark) {
            PlatformThemeColor(ZhihuBlue, ZhihuBlueDarkContainer, ZhihuBlueDarkText)
        } else {
            PlatformThemeColor(ZhihuBlue, ZhihuBlueLightContainer, ZhihuBlueLightText)
        }
        "douban", "com.douban.frodo" -> if (isDark) {
            PlatformThemeColor(DoubanGreen, DoubanGreenDarkContainer, DoubanGreenDarkText)
        } else {
            PlatformThemeColor(DoubanGreen, DoubanGreenLightContainer, DoubanGreenLightText)
        }
        "tieba", "com.baidu.tieba", "com.huanchengfly.tieba.post" -> if (isDark) {
            PlatformThemeColor(TiebaBlue, TiebaDarkContainer, TiebaDarkText)
        } else {
            PlatformThemeColor(TiebaBlue, TiebaLightContainer, TiebaLightText)
        }
        "weibo", "com.sina.weibo", "com.weico.international" -> if (isDark) {
            PlatformThemeColor(WeiboOrange, Color(0xFF3B2314), Color(0xFFFFB77A))
        } else {
            PlatformThemeColor(WeiboOrange, Color(0xFFFFF0E3), Color(0xFF963E00))
        }
        "twitter", "x", "com.twitter.android", "threads", "com.instagram.barcelona" -> if (isDark) {
            PlatformThemeColor(XBlack, XDarkContainer, XDarkText)
        } else {
            PlatformThemeColor(XBlack, XLightContainer, XLightText)
        }
        "reddit", "com.reddit.frontpage" -> if (isDark) {
            PlatformThemeColor(RedditOrange, RedditDarkContainer, RedditDarkText)
        } else {
            PlatformThemeColor(RedditOrange, RedditLightContainer, RedditLightText)
        }
        "coolapk", "com.coolapk.market" -> if (isDark) {
            PlatformThemeColor(CoolapkGreen, CoolapkDarkContainer, CoolapkDarkText)
        } else {
            PlatformThemeColor(CoolapkGreen, CoolapkLightContainer, CoolapkLightText)
        }
        "hupu", "com.hupu.games" -> if (isDark) {
            PlatformThemeColor(HupuRed, HupuRedDarkContainer, HupuRedDarkText)
        } else {
            PlatformThemeColor(HupuRed, HupuRedLightContainer, HupuRedLightText)
        }
        "xiaoheihe", "com.max.xiaoheihe" -> if (isDark) {
            PlatformThemeColor(XiaoheiheDark, XiaoheiheDarkContainer, XiaoheiheDarkText)
        } else {
            PlatformThemeColor(XiaoheiheDark, XiaoheiheLightContainer, XiaoheiheLightText)
        }
        "nga", "gov.pianzong.androidnga" -> if (isDark) {
            PlatformThemeColor(NgaAmber, NgaDarkContainer, NgaDarkText)
        } else {
            PlatformThemeColor(NgaAmber, NgaLightContainer, NgaLightText)
        }
        "bilibili", "tv.danmaku.bili", "com.bilibili.app.in" -> if (isDark) {
            PlatformThemeColor(BilibiliPink, BilibiliDarkContainer, BilibiliDarkText)
        } else {
            PlatformThemeColor(BilibiliPink, BilibiliLightContainer, BilibiliLightText)
        }
        "netease", "com.netease.cloudmusic" -> if (isDark) {
            PlatformThemeColor(NeteaseRed, NeteaseDarkContainer, NeteaseDarkText)
        } else {
            PlatformThemeColor(NeteaseRed, NeteaseLightContainer, NeteaseLightText)
        }
        "xiaohongshu", "com.xingin.xhs" -> if (isDark) {
            PlatformThemeColor(XiaohongshuRed, XiaohongshuDarkContainer, XiaohongshuDarkText)
        } else {
            PlatformThemeColor(XiaohongshuRed, XiaohongshuLightContainer, XiaohongshuLightText)
        }
        "stage1st", "me.ykrank.s1next" -> if (isDark) {
            PlatformThemeColor(Stage1stTeal, Stage1stDarkContainer, Stage1stDarkText)
        } else {
            PlatformThemeColor(Stage1stTeal, Stage1stLightContainer, Stage1stLightText)
        }
        else -> if (isDark) {
            PlatformThemeColor(IndexBlue, Color(0xFF2A2B30), Color(0xFFD0D0D5))
        } else {
            PlatformThemeColor(IndexDarkBlue, Color(0xFFF0F0F3), Color(0xFF4A4B50))
        }
    }
}
