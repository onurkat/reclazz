/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.inttest.http

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Runs a Groovy script in the server's HAC scripting console and returns its result, so a live
 * test can ask the running JVM what an endpoint does not show: a class a save added, a bean's
 * field. The admin password is read from the installation's local.properties and never printed.
 * Scripts run with commit=false.
 */
class HacClient(private val baseUrl: String, private val hybrisHome: Path, timeoutMs: Long = 60_000) {
    private val cookies = mutableMapOf<String, Cookie>()
    private val client: OkHttpClient
    private var loggedIn = false

    init {
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), SecureRandom()) }
        client = OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trust).hostnameVerifier { _, _ -> true }
            .followRedirects(true).followSslRedirects(true)
            .cookieJar(object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { cookies.forEach { this@HacClient.cookies[it.name] = it } }
                override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies.values.toList()
            })
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS).readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun page(path: String): String =
        client.newCall(Request.Builder().url(baseUrl + path).build()).execute().use { it.body?.string() ?: "" }

    private fun token(html: String, pattern: Regex): String =
        pattern.find(html)?.groupValues?.get(1) ?: error("HAC CSRF token not found")

    private fun login() {
        val password = Files.readAllLines(hybrisHome.resolve("config/local.properties"))
            .firstOrNull { it.startsWith("initialpassword.admin=") }?.substringAfter('=')?.trim()
            ?: error("initialpassword.admin missing from local.properties")
        val csrf = token(page("/hac/login"), Regex("name=\"_csrf\" value=\"([^\"]+)\""))
        val form = FormBody.Builder().add("j_username", "admin").add("j_password", password).add("_csrf", csrf).build()
        client.newCall(Request.Builder().url("$baseUrl/j_spring_security_check").post(form).build()).execute().close()
        loggedIn = true
    }

    /** The script's return value as text; a script that threw fails with the start of its stack trace. */
    fun groovy(script: String): String {
        if (!loggedIn) login()
        val csrf = token(page("/console/scripting"), Regex("name=\"_csrf\" content=\"([^\"]+)\""))
        val form = FormBody.Builder().add("script", script).add("scriptType", "groovy").add("commit", "false").build()
        val request = Request.Builder().url("$baseUrl/console/scripting/execute").post(form)
            .header("X-CSRF-TOKEN", csrf).header("Accept", "application/json").build()
        val body = client.newCall(request).execute().use { it.body?.string() ?: "" }
        val result = ObjectMapper().readTree(body)
        val trace = result.path("stacktraceText").asText("")
        check(trace.isEmpty()) { "HAC script failed: " + trace.take(600) }
        return result.path("executionResult").asText("")
    }
}
