package com.local.tgphotosync

import android.content.Context

internal object HomeAudioDestination {
    fun token(context: Context) = ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
    fun revision(context: Context) = ForwardingRoutes.credentialRevision(context, history = false)

}
