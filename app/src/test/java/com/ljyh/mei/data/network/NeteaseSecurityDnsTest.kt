package com.ljyh.mei.data.network

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class NeteaseSecurityDnsTest {
    @Test
    fun nativeSdkClientDelegatesDirectlyToNeteaseSecurityDns() {
        assertSame(NeteaseSecurityDns, SourceNativeSdk.createSecurityClient().dns)
    }

    @Test
    fun returnsSystemDnsAddressesDirectlyIncludingFakeIpAndDualStack() {
        val mixed = listOf(
            InetAddress.getByName("198.18.0.2"),
            InetAddress.getByName("fdfe:dcba:9876::2"),
            InetAddress.getByName("10.0.0.5"),
            InetAddress.getByName("fc00::5"),
        )
        val lookups = mutableListOf<String>()
        val resolver = Dns { host ->
            lookups += host
            mixed
        }

        assertEquals(mixed, NeteaseSecurityDns.lookup("ac.dun.163yun.com", resolver))
        assertEquals(listOf("ac.dun.163yun.com"), lookups)
        assertEquals(mixed, NeteaseSecurityDns.lookup("music.163.com", resolver))
    }

    @Test
    fun fallsBackToWatchManFallbackHostWhenPrimaryIsSinkholedOrMissing() {
        val fallbackFakeIp = listOf(
            InetAddress.getByName("0.0.0.0"),
            InetAddress.getByName("fdfe:dcba:9876::42"),
            InetAddress.getByName("198.18.0.42"),
        )
        val sinkholeResolver = Dns { host ->
            when (host) {
                "ac.dun.163yun.com" -> listOf(InetAddress.getByName("0.0.0.0"), InetAddress.getByName("127.0.0.1"))
                "ac.dun.163.com" -> fallbackFakeIp
                else -> throw UnknownHostException(host)
            }
        }
        assertEquals(
            listOf(InetAddress.getByName("fdfe:dcba:9876::42"), InetAddress.getByName("198.18.0.42")),
            NeteaseSecurityDns.lookup("ac.dun.163yun.com", sinkholeResolver),
        )

        val missingPrimaryResolver = Dns { host ->
            when (host) {
                "ac.dun.163.com" -> listOf(InetAddress.getByName("10.20.30.40"))
                else -> throw UnknownHostException(host)
            }
        }
        assertEquals(
            listOf(InetAddress.getByName("10.20.30.40")),
            NeteaseSecurityDns.lookup("ac.dun.163yun.com", missingPrimaryResolver),
        )
        assertThrows(UnknownHostException::class.java) {
            NeteaseSecurityDns.lookup("other.163.com", missingPrimaryResolver)
        }
    }
}
