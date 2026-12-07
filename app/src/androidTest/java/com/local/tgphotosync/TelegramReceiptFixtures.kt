package com.local.tgphotosync

/** 按 Telegram Bot API 的 Message 和 ResponseParameters 结构组装的脱敏回执。 */
internal object TelegramReceiptFixtures {
    // file_size 是可选的；只有确切知道本次上传字节数的用例才填入。
    fun document(messageId: Int, chatId: Long, bytes: Long? = null): String = """
        {"result":{
          "sender_chat":{"id":$chatId,"type":"channel","title":"演示频道"},
          "chat":{"id":$chatId,"type":"channel","title":"演示频道"},
          "date":1786041800,
          "document":{"file_id":"sample-file","file_unique_id":"sample-unique",
            "file_name":"Camera \"001\".mp4","mime_type":"video/mp4"${bytes?.let { ",\"file_size\":$it" }.orEmpty()}},
          "caption":"测试\\目录\/文件 \u4e2d\n带\"引号\" \uD83C\uDF09",
          "caption_entities":[{"offset":0,"length":2,"type":"underline"}],
          "message_id":$messageId
        },"ok":true}
    """.trimIndent()

    fun text(messageId: Int, chatId: Long) =
        """{"ok":true,"result":{"chat":{"id":$chatId,"type":"channel"},"message_id":$messageId,"text":"日期分割线"}}"""

    fun livePhoto(messageId: Int, chatId: Long) =
        """{"ok":true,"result":{"chat":{"id":$chatId,"type":"channel"},"message_id":$messageId,"live_photo":{"file_id":"test-motion"},"photo":[{"file_id":"test-cover"}]}}"""

    val migrated = """{"ok":false,"error_code":400,"description":"Bad Request: group chat was upgraded to a supergroup chat","parameters":{"migrate_to_chat_id":-1000123456789}}"""
    val forbidden = """{"ok":false,"error_code":403,"description":"Forbidden: bot was blocked by the user"}"""
    val rateLimited = """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 32","parameters":{"retry_after":32}}"""
    val duplicateMessageId = """{"ok":true,"result":{"message_id":876,"message_id":877}}"""
}
