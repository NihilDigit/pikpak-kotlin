package io.github.nihildigit.pikpak.internal

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets

internal actual fun defaultCdnHttpClient(perHostLimit: Int): HttpClient = HttpClient(Darwin) {
    engine {
        configureSession {
            // NSURLSession defaults to 4 connections per host on iOS and 6 on
            // macOS, both below any useful range-reader budget. There is no
            // protocol knob here: NSURLSession decides HTTP/1.1 vs h2 by ALPN,
            // and the CDN only offers 1.1, so the outcome is the same.
            setHTTPMaximumConnectionsPerHost(perHostLimit.toLong())
            setHTTPShouldUsePipelining(false)
        }
    }
    install(HttpTimeout) {
        connectTimeoutMillis = CDN_CONNECT_TIMEOUT_MS
        requestTimeoutMillis = Long.MAX_VALUE
        socketTimeoutMillis = CDN_SOCKET_TIMEOUT_MS
    }
    expectSuccess = false
}

internal actual fun defaultApiHttpClient(perHostLimit: Int): HttpClient = HttpClient(Darwin) {
    engine {
        configureSession {
            setHTTPMaximumConnectionsPerHost(perHostLimit.toLong())
        }
    }
    install(HttpTimeout) {
        connectTimeoutMillis = API_CONNECT_TIMEOUT_MS
        requestTimeoutMillis = API_REQUEST_TIMEOUT_MS
        socketTimeoutMillis = API_SOCKET_TIMEOUT_MS
    }
    expectSuccess = false
}

internal actual fun defaultWebSocketHttpClient(): HttpClient = HttpClient(Darwin) {
    install(WebSockets)
    install(HttpTimeout) {
        connectTimeoutMillis = API_CONNECT_TIMEOUT_MS
        requestTimeoutMillis = Long.MAX_VALUE
        socketTimeoutMillis = Long.MAX_VALUE
    }
    expectSuccess = false
}
