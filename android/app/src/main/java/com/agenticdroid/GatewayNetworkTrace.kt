package com.agenticdroid

import android.os.SystemClock
import android.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/** Debug transport timings. Records neither destination addresses nor request content. */
internal class GatewayNetworkTrace : EventListener() {
    private var started = 0L
    private var dnsStart = 0L
    private var connectionStart = 0L
    private var tlsStart = 0L
    private var dnsMs = 0L
    private var connectionMs = 0L
    private var tlsMs = 0L
    private var connectionId = 0

    private fun now() = SystemClock.elapsedRealtime()

    override fun callStart(call: Call) {
        started = now()
    }

    override fun dnsStart(call: Call, domainName: String) {
        dnsStart = now()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        dnsMs += now() - dnsStart
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectionStart = now()
    }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        connectionMs = now() - connectionStart
    }

    override fun secureConnectStart(call: Call) {
        tlsStart = now()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        tlsMs = now() - tlsStart
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        connectionId = System.identityHashCode(connection)
    }

    override fun requestHeadersStart(call: Call) {
        Log.d(
            "AgenticDroid",
            "Gateway transport: method=${call.request().method} reused=${connectionStart == 0L} " +
                "dns_ms=$dnsMs connect_ms=$connectionMs tls_ms=$tlsMs headers_ms=${now() - started} connection=$connectionId",
        )
    }
}
