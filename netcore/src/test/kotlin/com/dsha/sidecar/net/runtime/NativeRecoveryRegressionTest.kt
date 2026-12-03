package com.dsha.sidecar.net.runtime

import com.dsha.sidecar.net.dns.DnsProviderConfig
import com.dsha.sidecar.net.dns.native.*
import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.native.*
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import org.junit.Assert.*
import org.junit.Test

class NativeRecoveryRegressionTest {
    private val providers = mapOf("fixture" to mapOf("server" to "127.0.0.1"))
    private val mapping = mapOf("*" to mapOf("dnsName" to "fixture"))

    private fun dns(answer: NativeDnsAnswer) = NativeDnsResolver(
        DnsProviderConfig.normalize(providers), object : DnsTransport {
            override fun query(query: NativeDnsQuery) = CompletableFuture.completedFuture(answer)
        }, NativeDnsClock { 1 }, mapping = mapping)

    @Test fun systemFallbackHandlesEmptyAndExcludedProviderCandidates() {
        for (answer in listOf(
            NativeDnsAnswer(code = NativeDnsAnswerCode.NODATA, negativeTtlMillis = 1000),
            NativeDnsAnswer(code = NativeDnsAnswerCode.NXDOMAIN, negativeTtlMillis = 1000),
            NativeDnsAnswer(listOf(NativeDnsRecord("192.0.2.1", 1000))),
        )) dns(answer).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 2000, allowSystemDnsFallback = true)
            try {
                val selected = routes.select("localhost", 80, null, setOf("192.0.2.1"))
                assertTrue(selected.route.destination.address.isLoopbackAddress)
                assertNull(selected.dnsResult.providerKey)
            } finally { routes.close() }
        }
    }

    @Test fun systemFallbackRemainsOptInAndDoesNotReuseExcludedAddresses() {
        dns(NativeDnsAnswer(code = NativeDnsAnswerCode.NODATA, negativeTtlMillis = 1000)).use { dns ->
            for (enabled in listOf(false, true)) {
                val routes = NativeRuntimeRouteResolver(dns, 2000, enabled)
                try {
                    val excluded = InetAddress.getAllByName("localhost").map {
                        it.hostAddress.substringBefore('%')
                    }.toSet()
                    assertThrows(IOException::class.java) { routes.select("localhost", 80, null, excluded) }
                } finally { routes.close() }
            }
        }
    }

    @Test fun exhaustedPresetCandidatesCanUseSystemDns() {
        NativeDnsResolver(DnsProviderConfig.normalize(), object : DnsTransport {
            override fun query(query: NativeDnsQuery): CompletableFuture<NativeDnsAnswer> =
                throw AssertionError("Preset must not use the DNS transport")
        }, NativeDnsClock { 1 }, presets = mapOf("localhost" to listOf("192.0.2.1"))).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 2000, allowSystemDnsFallback = true)
            try {
                val first = routes.select("localhost", 80, null)
                assertEquals("192.0.2.1", first.route.destination.address.hostAddress)
                routes.feedback(first, NativeRuntimeSocketOutcome.CONNECT_FAILED)
                val next = routes.select("localhost", 80, null, setOf("192.0.2.1"))
                assertTrue(next.route.destination.address.isLoopbackAddress)
            } finally { routes.close() }
        }
    }

    @Test fun backupPreparationFailureContinuesToNextTargetWithinRetryBudget() {
        for ((times, succeeds) in listOf(1 to false, 2 to true)) {
            val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
                "dns" to mapOf("providers" to providers, "mapping" to mapping),
                "intercepts" to mapOf("browser.test" to mapOf(".*" to mapOf(
                    "retry" to mapOf("times" to times), "proxy" to "http://127.0.0.2/",
                    "backup" to listOf("http://missing.test/", "http://127.0.0.1/")))))))
            dns(NativeDnsAnswer(code = NativeDnsAnswerCode.NODATA, negativeTtlMillis = 1000)).use { dns ->
                val routes = NativeRuntimeRouteResolver(dns, 1000)
                try {
                    val adapter = NativeRuntimeRuleAdapter(config, routes)
                    val head = Http1RequestHead("GET", Http1Target.Origin("/"), "HTTP/1.1",
                        Http1Headers(listOf(Http1Header("Host", " browser.test"))))
                    val request = NativeProxyRequest(head, NativeAuthority("browser.test", 80), false, null)
                    val first = adapter.onRequest(request) as NativeRequestDecision.Forward
                    val rewritten = request.copy(head = first.head, authority = NativeAuthority("127.0.0.2", 80))
                    val next = adapter.retry(rewritten, first.route!!, 0, failure = IOException("connect failed"))
                    if (succeeds) assertEquals("127.0.0.1", next!!.route!!.destination.address.hostAddress)
                    else assertNull(next)
                    adapter.onExchangeComplete()
                } finally { routes.close() }
            }
        }
    }
}
