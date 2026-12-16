package dev.sherry.wcs.features.items

import androidx.annotation.StringRes
import dev.sherry.wcs.R

/** 消息类别 — 供屏蔽消息/自定义通知等按类型过滤的规则共用。 */
enum class MessageKind {
    TEXT,
    QUOTE,
    IMAGE,
    VIDEO,
    VOICE,

    /** 链接、文件、笔记与合并转发的聊天记录。 */
    LINK,
    MUSIC,
    MINI_PROGRAM,
    CARD,
    EMOJI,
    RED_PACKET,
    TRANSFER,
    VOIP,
    LOCATION,
    SYSTEM,
    PAT,
    CHANNELS_VIDEO,
    UNKNOWN;

    /** 文本与引用：关键词规则会检查的类别。 */
    val isTextLike: Boolean
        get() = this == TEXT || this == QUOTE

    /** 供设置界面与通知详情使用的类别名称。 */
    @get:StringRes
    val labelRes: Int
        get() = when (this) {
            TEXT -> R.string.message_type_text
            QUOTE -> R.string.message_type_quote
            IMAGE -> R.string.message_type_image
            VIDEO -> R.string.message_type_video
            VOICE -> R.string.message_type_voice
            LINK -> R.string.message_type_link
            MUSIC -> R.string.message_type_music
            MINI_PROGRAM -> R.string.message_kind_mini_program
            CARD -> R.string.message_type_card
            EMOJI -> R.string.message_type_sticker
            RED_PACKET -> R.string.message_type_red_packet
            TRANSFER -> R.string.message_type_transfer
            VOIP -> R.string.message_type_voip
            LOCATION -> R.string.message_type_location
            SYSTEM -> R.string.message_type_system
            PAT -> R.string.message_type_pat
            CHANNELS_VIDEO -> R.string.message_type_account_video
            UNKNOWN -> R.string.message_type_unknown
        }

    companion object {
        private val APP_TYPE_REGEX =
            Regex("<appmsg[^>]*>.*?<type>(\\d+)</type>", RegexOption.DOT_MATCHES_ALL)
        private val TITLE_REGEX =
            Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</title>", RegexOption.DOT_MATCHES_ALL)

        /** 根据原始消息类型与内容（已去掉群聊前缀）归类。 */
        fun classify(rawType: Int, content: String): MessageKind =
            when (rawType) {
                1 -> TEXT
                3 -> IMAGE
                34 -> VOICE
                42 -> CARD
                43, 62 -> VIDEO
                47, 1048625 -> EMOJI
                48 -> LOCATION
                50, 52, 53 -> VOIP
                10002 -> if (content.contains("type=\"pat\"")) PAT else SYSTEM
                9999, 10000 -> SYSTEM
                49 -> classifyApp(APP_TYPE_REGEX.find(content)?.groupValues?.get(1)?.toIntOrNull())
                else -> classifyComposite(rawType)
            }

        private fun classifyApp(appType: Int?): MessageKind =
            when (appType) {
                57 -> QUOTE
                62 -> PAT
                2000 -> TRANSFER
                2001 -> RED_PACKET
                3, 76 -> MUSIC
                33, 36, 44 -> MINI_PROGRAM
                51, 63 -> CHANNELS_VIDEO
                8 -> EMOJI
                4, 5, 6, 19, 24, 74 -> LINK
                else -> UNKNOWN
            }

        private fun classifyComposite(code: Int): MessageKind =
            when (code) {
                822083633 -> QUOTE
                922746929 -> PAT
                419430449 -> TRANSFER
                436207665, 469762097 -> RED_PACKET
                16777265, 974127153, 1090519089, 805306417 -> LINK
                1040187441 -> MUSIC
                754974769, 771751985, 973078577 -> CHANNELS_VIDEO
                else -> UNKNOWN
            }

        /** 关键词规则匹配的文本：文本消息，或引用的回复标题。 */
        fun textOf(kind: MessageKind, content: String): String =
            when (kind) {
                TEXT -> content
                QUOTE -> TITLE_REGEX.find(content)?.groupValues?.get(1).orEmpty()
                else -> ""
            }
    }
}
