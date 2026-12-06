package com.local.tgphotosync

import java.util.Locale

data class SyncConfig(
    val token: String,
    val channels: Map<String, String>,
    val unified: Boolean = false
) {
    fun historyTarget(year: Int): String? = channels[if (unified) "default" else year.toString()]

    override fun toString(): String = "SyncConfig(targets=${channels.size}, unified=$unified)"

    companion object {
        const val PREFS_NAME = "tg_sync_prefs"
        const val KEY_TOKEN = "token"
        const val KEY_HISTORY_TOKEN = "history_token"
        const val KEY_CHANNEL_MAP = "channelMap"

        private val tokenPattern = Regex("[0-9]+:[A-Za-z0-9_-]+")
        private val yearPattern = Regex("[0-9]{4}")
        private val privateChannelPattern = Regex("-100[0-9]+")
        private val publicChannelPattern = Regex("@[A-Za-z0-9_]{1,32}")

        fun validateToken(token: String): String {
            val trimmedToken = token.trim()
            require(trimmedToken.isNotEmpty()) { "请输入 Telegram 机器人令牌" }
            val botId = trimmedToken.substringBefore(':', "").toLongOrNull()
            require(trimmedToken.length in 3..512 && tokenPattern.matches(trimmedToken) && botId != null && botId > 0) {
                "机器人令牌格式不正确，请粘贴从 @BotFather 获取的完整令牌（本地仅检查格式）"
            }
            return trimmedToken
        }

        fun parse(token: String, rawMap: String): SyncConfig {
            val trimmedToken = validateToken(token)
            val channels = linkedMapOf<String, String>()
            rawMap.lineSequence().forEachIndexed { index, rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed

                val parts = line.split('=', limit = 2)
                val lineNumber = index + 1
                require(parts.size == 2) { "第 $lineNumber 行应为 年份=频道 或 default=频道" }

                val year = parts[0].trim().lowercase(Locale.ROOT)
                require(year == "default" || (yearPattern.matches(year) && year != "0000")) {
                    "第 $lineNumber 行请填写四位年份或 default"
                }

                val target = parts[1].trim()
                val channel = when {
                    privateChannelPattern.matches(target) && target.toLongOrNull() != null -> target
                    publicChannelPattern.matches(target) -> target.lowercase(Locale.ROOT)
                    else -> throw IllegalArgumentException(
                        "第 $lineNumber 行请填写 -100 开头的频道 ID 或 @公开频道名"
                    )
                }

                require(!channels.containsKey(year)) { "第 $lineNumber 行的年份或 default 重复" }
                channels[year] = channel
            }
            require(channels.isNotEmpty()) { "请至少填写一个年份频道或兜底频道" }
            return SyncConfig(trimmedToken, channels.toMap())
        }
    }
}
