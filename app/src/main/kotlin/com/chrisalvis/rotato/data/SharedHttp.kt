package com.chrisalvis.rotato.data

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The app's one HTTP stack. Every client is made from [base], so they share a connection pool
 * and thread pool instead of each opening their own, and every request passes the Never-tag
 * [BlockedImageGate]: code added later can't load a blocked post's image by picking the wrong client.
 */
object SharedHttp {
    val base: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(BlockedImageGate.interceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // Images from one site share a connection. When the phone changes network that connection
        // can die without a word, and everything on it hung until the read timeout.
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    /** [base] with other timeouts; the pools and the gate are still shared. */
    fun withTimeouts(connectSeconds: Long, readSeconds: Long): OkHttpClient = base.newBuilder()
        .connectTimeout(connectSeconds, TimeUnit.SECONDS)
        .readTimeout(readSeconds, TimeUnit.SECONDS)
        .build()
}
