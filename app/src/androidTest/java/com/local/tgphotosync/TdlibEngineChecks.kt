package com.local.tgphotosync

import android.app.Instrumentation
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import org.drinkless.tdlib.TdApi
import java.io.Closeable
import java.io.File

/**
 * 增强通道离线检查：TDLib 能在模拟器加载；MTProxy 链接解析与校验；应用密钥加密保存；
 * 引擎启动后参数被接受、进入机器人登录步骤；MTProxy 与「跟随网络设置」真正写入 TDLib；断网时给出中文原因。
 */
internal fun checkTdlibEngine(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    check(TdlibEngine.available()) { "TDLib 没能在模拟器上加载" }

    // MTProxy 链接与手动填写校验。
    val secret = "ee" + "0123456789abcdef0123456789abcdef" + "6578616d706c652e636f6d"
    check(parseMtProxyLink("tg://proxy?server=192.0.2.10&port=443&secret=$secret") == MtProxy("192.0.2.10", 443, secret))
    check(parseMtProxyLink("https://t.me/proxy?server=mt.example.com&port=8443&secret=dd0123456789abcdef0123456789abcdef") ==
        MtProxy("mt.example.com", 8443, "dd0123456789abcdef0123456789abcdef"))
    // Base64 写法的密钥含「+」时，不能被当成空格。
    check(parseMtProxyLink("tg://proxy?server=192.0.2.11&port=443&secret=ABCD+efgh/ijklmnopqrstuvw")?.secret ==
        "ABCD+efgh/ijklmnopqrstuvw") { "MTProxy 密钥里的「+」被解析成了空格" }
    check(parseMtProxyLink("https://t.me/socks?server=a&port=1") == null)
    check(parseMtProxyLink("tg://proxy?server=a&secret=b") == null) { "缺少端口应识别失败" }
    check(parseMtProxyLink("ss://abc@192.0.2.1:1#a") == null)
    check(validateMtProxy(MtProxy("192.0.2.10", 443, secret)) == null)
    check(validateMtProxy(MtProxy("192.0.2.10", 70000, secret)) != null)
    check(validateMtProxy(MtProxy("bad host!", 443, secret)) != null)
    check(validateMtProxy(MtProxy("192.0.2.10", 443, "短")) != null)
    val mtproxyHint = (ClashProfile.classify("tg://proxy?server=192.0.2.10&port=443&secret=$secret") as ClashImport.Unsupported).reason
    check("增强通道" in mtproxyHint) { "内置代理页应引导到增强通道：$mtproxyHint" }
    output.putString("tdlib_links", "PASS: TDLib 在模拟器加载成功；MTProxy 链接解析与填写校验正确，内置代理页会引导到增强通道")

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    Closeable {
        TdlibEngine.close()
        TdlibSettings.clear(ctx)
        File(ctx.filesDir, "tdlib").deleteRecursively()
        ctx.getSharedPreferences("telegram_network", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }.use {
        check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
        check(TdlibSettings.saveCredentials(ctx, "abc", "0123456789abcdef0123456789abcdef") != null)
        check(TdlibSettings.saveCredentials(ctx, "123456", "不是密钥") != null)
        val hash = "0123456789abcdef0123456789abcdef"
        check(TdlibSettings.saveCredentials(ctx, " 123456 ", hash.uppercase()) == null)
        check(TdlibSettings.apiId(ctx) == 123456 && TdlibSettings.apiHash(ctx) == hash)
        val stored = TdlibSettings.prefs(ctx).getString("api_hash", null).orEmpty()
        check(stored.startsWith("tgv1:") && hash !in stored) { "应用密钥没有加密保存" }
        check(TdlibSettings.saveMtProxy(ctx, MtProxy("192.0.2.10", 443, secret)) == null)
        check(secret !in TdlibSettings.prefs(ctx).all.values.joinToString()) { "MTProxy 密钥没有加密保存" }
        output.putString("tdlib_settings", "PASS: 应用编号与密钥校验正确，密钥和 MTProxy 密钥均加密保存")

        // 断网：参数被接受并进入机器人登录步骤，MTProxy 已写入 TDLib，给出中文原因。
        val offline = runCatching { TdlibEngine.connect(ctx, timeoutMs = 8_000) }.exceptionOrNull()
        check(offline is TdlibFailure && offline.raw == "TIMEOUT") { "断网时应超时：$offline" }
        check(offline.message == "手机没有网络，请连接网络后重试" || offline.message!!.startsWith("连不上")) { "断网原因不符：${offline.message}" }
        val auth = TdlibEngine.authorizationState()
        check(auth is TdApi.AuthorizationStateWaitPhoneNumber) { "参数没有被接受：$auth" }
        val proxies = TdlibEngine.query(TdApi.GetProxies()).proxies
        check(proxies.size == 1 && proxies[0].isEnabled && proxies[0].proxy.server == "192.0.2.10" &&
            proxies[0].proxy.port == 443 && proxies[0].proxy.type is TdApi.ProxyTypeMtproto) { "MTProxy 没有写入 TDLib" }

        // 改为跟随网络设置（直连）：TDLib 里不再有启用的代理。
        check(TdlibSettings.saveFollowNetwork(ctx))
        runCatching { TdlibEngine.connect(ctx, timeoutMs = 3_000) }
        check(TdlibEngine.query(TdApi.GetProxies()).proxies.none { it.isEnabled }) { "改为直连后仍有启用的代理" }
        // 改为跟随网络设置（HTTP 代理）：写入 HTTP 代理。
        TelegramRouteSettings(ctx).save(TelegramRouteConfig(TelegramRouteMode.NODE_ONLY, "192.0.2.20", 8080))
        runCatching { TdlibEngine.connect(ctx, timeoutMs = 3_000) }
        val http = TdlibEngine.query(TdApi.GetProxies()).proxies.single { it.isEnabled }
        check(http.proxy.server == "192.0.2.20" && http.proxy.port == 8080 && http.proxy.type is TdApi.ProxyTypeHttp)
        // 更换令牌后重新建立会话：回调线程已在运行，新客户端的首个状态更新最容易早于创建函数返回，
        // 连续换三次都必须重新进入机器人登录步骤，不能卡在等待参数。
        for (round in 1..3) {
            check(ForwardingRoutes.saveBotToken(ctx, "12345678$round:OnlyForOfflineFixtureABCDEFGHIJKLMNO$round", history = false))
            runCatching { TdlibEngine.connect(ctx, timeoutMs = 4_000) }
            val state = TdlibEngine.authorizationState()
            check(state is TdApi.AuthorizationStateWaitPhoneNumber) { "第 $round 次更换令牌后没有进入登录步骤：$state" }
        }
        output.putString("tdlib_offline_engine", "PASS: 引擎启动并进入机器人登录步骤；MTProxy、直连、HTTP 代理三种路线都正确写入 TDLib；连续更换令牌三次都能重新登录；断网时提示「${offline.message}」")
    }
}
