package com.local.tgphotosync

import java.util.Locale

private enum class PhotoSourceApp(val label: String) {
    REDNOTE("小红书"),
    HONOR_OF_KINGS("王者荣耀"),
    WECHAT("微信")
}

private val sourceAppsByPackage = mapOf(
    "com.xingin.xhs" to PhotoSourceApp.REDNOTE,
    "com.tencent.tmgp.sgame" to PhotoSourceApp.HONOR_OF_KINGS,
    "com.levelinfinite.sgameglobal" to PhotoSourceApp.HONOR_OF_KINGS,
    "com.tencent.mm" to PhotoSourceApp.WECHAT
)

private val sourceAppsByDirectory = mapOf(
    "小红书" to PhotoSourceApp.REDNOTE,
    "xiaohongshu" to PhotoSourceApp.REDNOTE,
    "rednote" to PhotoSourceApp.REDNOTE,
    "王者荣耀" to PhotoSourceApp.HONOR_OF_KINGS,
    "honorofkings" to PhotoSourceApp.HONOR_OF_KINGS,
    "微信" to PhotoSourceApp.WECHAT,
    "wechat" to PhotoSourceApp.WECHAT,
    "weixin" to PhotoSourceApp.WECHAT
)

private val screenshotDirectories = setOf("screenshot", "screenshots", "截图", "截屏", "屏幕截图")
private val sharedMediaDirectories = setOf("dcim", "pictures", "download", "downloads")
private val screenshotFilePrefix = Regex("""^(screenshot|screen[ _-]?shot|截屏|截图|屏幕截图)[_ -]*\d""")
private val screenshotPackageSuffix = Regex(
    """[_ -](${sourceAppsByPackage.keys.joinToString("|") { Regex.escape(it) }})(?: \(\d+\))?$"""
)

internal fun isPhotoScreenshot(fileName: String, relativePath: String?): Boolean {
    val stem = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
    return screenshotFilePrefix.containsMatchIn(stem) ||
        relativePath.orEmpty().lowercase(Locale.ROOT).split('/').any { it in screenshotDirectories }
}

/** 只识别系统相册已知信息，输出固定标签，无法确定时省略来源。 */
internal fun inferPhotoSource(fileName: String, relativePath: String?, ownerPackage: String?): String? {
    val stem = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
    if (screenshotFilePrefix.containsMatchIn(stem)) {
        val packageName = screenshotPackageSuffix.find(stem)?.groupValues?.get(1)
        sourceAppsByPackage[packageName]?.let { return it.label }
    }

    val directories = relativePath.orEmpty().trim('/').lowercase(Locale.ROOT).split('/')
    val directoryApp = sourceFromDirectory(directories)
    val ownerApp = sourceAppsByPackage[ownerPackage?.trim()?.lowercase(Locale.ROOT)]
    if (directoryApp != null && ownerApp != null && directoryApp != ownerApp) return null
    return (ownerApp ?: directoryApp)?.label
}

private fun sourceFromDirectory(path: List<String>): PhotoSourceApp? {
    val top = path.firstOrNull()
    val folder = path.getOrNull(1)
    if (top == "android" && folder == "media") return sourceAppsByPackage[path.getOrNull(2)]
    if (top == "tencent" && folder == "micromsg" && path.getOrNull(2) == "weixin") {
        return PhotoSourceApp.WECHAT
    }
    if (top !in sharedMediaDirectories) return null
    val name = if (folder in screenshotDirectories) path.getOrNull(2) else folder
    return sourceAppsByPackage[name] ?: sourceAppsByDirectory[name]
}
