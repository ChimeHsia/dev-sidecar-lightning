package com.dsha.sidecar.net.runtime

import com.dsha.sidecar.net.dns.DnsProviderConfig
import com.dsha.sidecar.net.dns.native.*
import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.native.*
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class NativeReviewRegressionTest {
    private val providers = mapOf("fixture" to mapOf("server" to "127.0.0.1", "forSNI" to true))
    private val mapping = mapOf("*" to mapOf("dnsName" to "fixture"))

    private fun request(host: String = "browser.test", method: String = "GET") = NativeProxyRequest(
        Http1RequestHead(method, Http1Target.Origin("/"), "HTTP/1.1",
            Http1Headers(listOf(Http1Header("Host", " $host")))), NativeAuthority(host, 443), true, null)

    private fun dns(answer: (NativeDnsQuery) -> CompletableFuture<NativeDnsAnswer>,
        mapped: Boolean = true) = NativeDnsResolver(DnsProviderConfig.normalize(providers), object : DnsTransport {
        override fun query(query: NativeDnsQuery) = answer(query)
    }, NativeDnsClock { 1 }, mapping = if (mapped) mapping else emptyMap())

    @Test fun sniAndVerifyHostNeverImplicitlyDisableVerificationInBrowserCompatibilityMode() {
        for (rule in listOf(
            mapOf("sni" to "cover.test"), mapOf("verifyHost" to "certificate.test"),
            mapOf("proxy" to "https://mirror.test/", "sni" to "cover.test"),
            mapOf("proxy" to "https://mirror.test/", "sni" to ""),
        )) {
            val config = config(rule)
            dns({ CompletableFuture.completedFuture(NativeDnsAnswer(listOf(NativeDnsRecord("127.0.0.1", 1000)))) }).use { dns ->
                val routes = NativeRuntimeRouteResolver(dns, 1000)
                try {
                    val adapter = NativeRuntimeRuleAdapter(config, routes, legacyTlsCompatibility = true)
                    val decision = adapter.onRequest(request()) as NativeRequestDecision.Forward
                    val policy = decision.route!!.tls!!
                    assertEquals(UpstreamTrustMode.STRICT, policy.trustMode)
                    assertEquals(rule["verifyHost"] ?: if (rule.containsKey("proxy")) "mirror.test" else "browser.test",
                        policy.verifyHost)
                    if (rule["sni"] == "") assertNull(policy.sniHost)
                    adapter.onExchangeComplete()
                } finally { routes.close() }
            }
        }
    }

    @Test fun explicitTrustOptOutStillWorksWithProxyAndStandaloneSni() {
        for (rule in listOf(
            mapOf("sni" to "cover.test", "unVerifySsl" to true),
            mapOf("proxy" to "https://mirror.test/", "ssl" to false),
            mapOf("proxy" to "https://mirror.test/", "sni" to "cover.test", "ssl" to false),
        )) dns({ CompletableFuture.completedFuture(NativeDnsAnswer(listOf(NativeDnsRecord("127.0.0.1", 1000)))) }).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 1000)
            try {
                val adapter = NativeRuntimeRuleAdapter(config(rule), routes, legacyTlsCompatibility = true)
                val decision = adapter.onRequest(request()) as NativeRequestDecision.Forward
                assertEquals(UpstreamTrustMode.UNVERIFIED, decision.route!!.tls!!.trustMode)
                adapter.onExchangeComplete()
            } finally { routes.close() }
        }
    }

    @Test fun primaryPreparationFailureTriesBackupsAndSharesTheRetryBudget() {
        for ((times, succeeds) in listOf(1 to false, 2 to true)) {
            val queries = mutableListOf<String>()
            dns({ query ->
                queries.add(query.hostname)
                CompletableFuture.completedFuture(NativeDnsAnswer(code = NativeDnsAnswerCode.NODATA))
            }).use { dns ->
                val routes = NativeRuntimeRouteResolver(dns, 1000)
                try {
                    val adapter = NativeRuntimeRuleAdapter(config(mapOf(
                        "retry" to mapOf("times" to times), "proxy" to "https://missing.test/",
                        "backup" to listOf("https://missing-backup.test/", "https://127.0.0.1/"))), routes)
                    if (succeeds) {
                        val next = adapter.onRequest(request()) as NativeRequestDecision.Forward
                        assertEquals("127.0.0.1", next.route!!.destination.address.hostAddress)
                        assertNull(adapter.retry(request("127.0.0.1"), next.route, 0, IOException("connect failed")))
                    } else assertThrows(IOException::class.java) { adapter.onRequest(request()) }
                    assertEquals(listOf("missing.test", "missing-backup.test"), queries)
                    adapter.onExchangeComplete()
                } finally { routes.close() }
            }
        }
    }

    @Test fun initialPreparationFailureDoesNotRetryUnauthorizedMethods() {
        dns({ CompletableFuture.completedFuture(NativeDnsAnswer(code = NativeDnsAnswerCode.NODATA)) }).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 1000)
            try {
                val adapter = NativeRuntimeRuleAdapter(config(mapOf("proxy" to "https://missing.test/",
                    "backup" to listOf("https://127.0.0.1/"))), routes)
                assertThrows(IOException::class.java) { adapter.onRequest(request(method = "POST")) }
                adapter.onExchangeComplete()
            } finally { routes.close() }
        }
    }

    @Test fun exceptionalDnsCanUseOptInSystemFallbackWithoutSwallowingCancellation() {
        for (enabled in listOf(false, true)) {
            dns({ CompletableFuture<NativeDnsAnswer>().apply { completeExceptionally(IOException("transport failed")) } }).use { dns ->
                val routes = NativeRuntimeRouteResolver(dns, 2000, enabled)
                try {
                    if (enabled) assertTrue(routes.select("localhost", 443, null).route.destination.address.isLoopbackAddress)
                    else assertThrows(IOException::class.java) { routes.select("localhost", 443, null) }
                    val excluded = InetAddress.getAllByName("localhost").map { it.hostAddress.substringBefore('%') }.toSet()
                    assertThrows(IOException::class.java) { routes.select("localhost", 443, null, excluded) }
                } finally { routes.close() }
            }
        }
        dns({ CompletableFuture<NativeDnsAnswer>().apply { cancel(true) } }).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 2000, true)
            try {
                assertThrows(java.util.concurrent.CancellationException::class.java) {
                    routes.select("localhost", 443, null)
                }
            } finally { routes.close() }
        }
    }

    @Test fun unmappedSniUsesProtectedProviderAndPlainRequestsKeepTheirSelection() {
        val queries = AtomicInteger()
        dns({ query ->
            queries.incrementAndGet()
            assertEquals("provider:fixture", query.provider.key)
            CompletableFuture.completedFuture(NativeDnsAnswer(listOf(NativeDnsRecord("127.0.0.1", 1000))))
        }, mapped = false).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 1000)
            try {
                val adapter = NativeRuntimeRuleAdapter(config(mapOf("sni" to "cover.test")), routes)
                val forwarded = adapter.onRequest(request()) as NativeRequestDecision.Forward
                assertTrue(forwarded.route!!.destination.address.isLoopbackAddress)
                assertEquals(1, queries.get())
                assertThrows(IOException::class.java) { routes.select("plain.test", 80, null) }
                assertEquals(1, queries.get())
                adapter.onExchangeComplete()
            } finally { routes.close() }
        }
    }

    @Test fun exceptionalDnsFallbackPreservesTheSelectedAddressFamily() {
        val familyProviders = mapOf("fixture" to mapOf("server" to "127.0.0.1", "family" to 4))
        NativeDnsResolver(DnsProviderConfig.normalize(familyProviders), object : DnsTransport {
            override fun query(query: NativeDnsQuery) = CompletableFuture<NativeDnsAnswer>().apply {
                completeExceptionally(IOException("transport failed"))
            }
        }, NativeDnsClock { 1 }, mapping = mapping).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 2000, true)
            try {
                val selected = routes.select("localhost", 443, null)
                assertEquals(NativeDnsFamily.IPV4, selected.dnsResult.family)
                assertTrue(selected.route.destination.address is java.net.Inet4Address)
            } finally { routes.close() }
        }
    }

    private fun config(rule: Map<String, Any?>) = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
        "setting" to mapOf("verifySsl" to true),
        "intercepts" to mapOf("browser.test" to mapOf(".*" to rule)))))
}
