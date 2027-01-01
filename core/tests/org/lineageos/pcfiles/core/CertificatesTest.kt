package org.lineageos.pcfiles.core

import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Two self-signed certificates for 192.168.1.10 (the same subject, different keys), valid for 100 years. */
private const val FIRST_PEM = """-----BEGIN CERTIFICATE-----
MIIBcDCCARWgAwIBAgIBATAKBggqhkjOPQQDAjAmMRUwEwYDVQQDDAwxOTIuMTY4
LjEuMTAxDTALBgNVBAoMBEhvbWUwIBcNMjcwMTAxMjAzNDEyWhgPMjEyNjEyMDgy
MDM0MTJaMCYxFTATBgNVBAMMDDE5Mi4xNjguMS4xMDENMAsGA1UECgwESG9tZTBZ
MBMGByqGSM49AgEGCCqGSM49AwEHA0IABC1jMmhO7bI+GAveMLJVc6HArVsY5JXi
uRD3LY2wXIqSd3853bnmM1Wqb7CqgQ7CN4Avxx79hsz5LL2irx4qMJCjMjAwMB0G
A1UdDgQWBBQjCpCYBteT/xuYmlXXyY/e27xz6TAPBgNVHRMBAf8EBTADAQH/MAoG
CCqGSM49BAMCA0kAMEYCIQCfl0LElneBJ9/OvIlwYawWZyXAyLUp8YPLq9KtOgXs
yQIhAOqkdx+LTXmSHoQjSPEl3V4Z9sWIh6pqY9sWghuDW9Jn
-----END CERTIFICATE-----"""

private const val SECOND_PEM = """-----BEGIN CERTIFICATE-----
MIIBbzCCARWgAwIBAgIBAjAKBggqhkjOPQQDAjAmMRUwEwYDVQQDDAwxOTIuMTY4
LjEuMTAxDTALBgNVBAoMBEhvbWUwIBcNMjcwMTAxMjAzNDEyWhgPMjEyNjEyMDgy
MDM0MTJaMCYxFTATBgNVBAMMDDE5Mi4xNjguMS4xMDENMAsGA1UECgwESG9tZTBZ
MBMGByqGSM49AgEGCCqGSM49AwEHA0IABFgxD1BJR6eD2/oXqg7C+fcne5HelaD9
+X/0GV4LZ6SPWhU4WJTc+/jynhpdTxYVbhEo6dMYha0E/PzEFxMFIaSjMjAwMB0G
A1UdDgQWBBQX/KIJVq6vadtVBWTqMsmNx4QBSzAPBgNVHRMBAf8EBTADAQH/MAoG
CCqGSM49BAMCA0gAMEUCICk0CU0K7bTYJK8nSKrNY1+kH68hhNZEu0JXLNkuJ3QX
AiEAs5smsPM9wsgPk6/LxGyUdom2GmX8og6VoBDHUaaWP9k=
-----END CERTIFICATE-----"""

/** `openssl x509 -fingerprint -sha256` of the two certificates. */
private const val FIRST_SHA256 = "3C:D8:77:79:04:09:AD:69:28:74:B2:9E:73:D3:F1:AB:4A:CB:24:2A:58:51:22:5E:BB:05:1B:01:A1:FE:C8:DB"
private const val SECOND_SHA256 = "37:63:B2:2A:52:96:9E:72:95:3C:1C:FC:6C:AF:81:DB:38:8F:C1:D3:EB:1F:FC:A8:05:22:35:89:A3:88:8D:3A"
private const val HOST = "192.168.1.10"
private const val PORT = 443

private fun parse(pem: String): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate

private val FIRST = arrayOf(parse(FIRST_PEM))
private val SECOND = arrayOf(parse(SECOND_PEM))

/** The platform's answer: every chain trusted (a certificate from a public authority) or none (self-signed). */
private class FakeSystem(private val isTrusted: Boolean) : X509TrustManager {
    var checks = 0

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        checks++
        if (!isTrusted) throw CertificateException("Trust anchor for certification path not found.")
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private fun rejectionOf(action: () -> Unit): UntrustedCertificateException {
    try {
        action()
    } catch (error: UntrustedCertificateException) {
        return error
    }
    fail("the certificate was accepted")
    throw AssertionError()
}

class CertificateFingerprintTest {
    @Test
    fun sha256IsTheHexOfTheDerBytesInPairs() {
        assertEquals(FIRST_SHA256, CertificateFingerprints.sha256(FIRST[0]))
        assertEquals(SECOND_SHA256, CertificateFingerprints.sha256(SECOND[0]))
    }

    @Test
    fun serverCertificateCarriesWhatThePersonChecks() {
        val shown = ServerCertificate.of(HOST, PORT, FIRST[0])
        assertEquals(HOST, shown.host)
        assertEquals(PORT, shown.port)
        assertEquals(FIRST_SHA256, shown.fingerprint)
        assertEquals("O=Home,CN=192.168.1.10", shown.subject)
        assertEquals(1_798_835_652_000L, shown.validFrom)
        assertEquals(4_952_435_652_000L, shown.validUntil)
        assertEquals("192.168.1.10:443", shown.address)
    }

    @Test
    fun addressOfAnIpv6ServerHasBrackets() {
        assertEquals("[fd00::1]:8443", ServerCertificate("fd00::1", 8443, "", "", 0, 0).address)
    }
}

class PinnedTrustTest {
    @Test
    fun selfSignedWithoutPinAsksThePerson() {
        val rejection = rejectionOf { PinnedTrustManager(FakeSystem(false), HOST, PORT, null).checkServerTrusted(FIRST, "ECDHE_ECDSA") }
        assertFalse(rejection.isChanged)
        assertEquals(FIRST_SHA256, rejection.certificate.fingerprint)
        assertEquals(HOST, rejection.certificate.host)
    }

    @Test
    fun pinnedFingerprintIsTrusted() {
        PinnedTrustManager(FakeSystem(false), HOST, PORT, FIRST_SHA256).checkServerTrusted(FIRST, "ECDHE_ECDSA")
    }

    @Test
    fun pinComparisonIgnoresCaseAndColons() {
        PinnedTrustManager(FakeSystem(false), HOST, PORT, FIRST_SHA256.lowercase().replace(":", "")).checkServerTrusted(FIRST, "ECDHE_ECDSA")
    }

    @Test
    fun changedCertificateIsRefusedAndMarkedChanged() {
        val rejection = rejectionOf { PinnedTrustManager(FakeSystem(false), HOST, PORT, FIRST_SHA256).checkServerTrusted(SECOND, "ECDHE_ECDSA") }
        assertTrue(rejection.isChanged)
        assertEquals(SECOND_SHA256, rejection.certificate.fingerprint)
    }

    @Test
    fun systemTrustedCertificateNeedsNoPin() {
        val system = FakeSystem(true)
        PinnedTrustManager(system, HOST, PORT, null).checkServerTrusted(FIRST, "ECDHE_ECDSA")
        assertEquals(1, system.checks)
    }

    @Test
    fun systemTrustedCertificateWinsOverAnOldPin() {
        // The server moved from a self-signed certificate to one the system trusts: nothing to ask.
        PinnedTrustManager(FakeSystem(true), HOST, PORT, FIRST_SHA256).checkServerTrusted(SECOND, "ECDHE_ECDSA")
    }

    @Test
    fun systemTrustedNamingTheHostIsAccepted() {
        PinnedTrustManager(FakeSystem(true), HOST, PORT, null).checkNamed(FIRST, isNamed = true)
    }

    @Test
    fun certificateNotNamingTheHostAsksWithoutPin() {
        val rejection = rejectionOf { PinnedTrustManager(FakeSystem(true), HOST, PORT, null).checkNamed(FIRST, isNamed = false) }
        assertFalse(rejection.isChanged)
    }

    @Test
    fun certificateNotNamingTheHostIsTrustedWhenPinned() {
        PinnedTrustManager(FakeSystem(true), HOST, PORT, FIRST_SHA256).checkNamed(FIRST, isNamed = false)
    }

    @Test
    fun certificateNotNamingTheHostAndChangedIsRefused() {
        val rejection = rejectionOf { PinnedTrustManager(FakeSystem(true), HOST, PORT, FIRST_SHA256).checkNamed(SECOND, isNamed = false) }
        assertTrue(rejection.isChanged)
    }

    @Test
    fun emptyChainIsNeverTrusted() {
        try {
            PinnedTrustManager(FakeSystem(false), HOST, PORT, FIRST_SHA256).checkServerTrusted(emptyArray(), "ECDHE_ECDSA")
            fail("an empty chain was accepted")
        } catch (error: CertificateException) {
            assertFalse(error is UntrustedCertificateException)
        }
    }

    @Test
    fun socketCheckGoesThroughTheSystemsHostAwareCheck() {
        var socketChecks = 0
        val system = object : X509ExtendedTrustManager() {
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
                socketChecks++
                throw CertificateException("not trusted")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        PinnedTrustManager(system, HOST, PORT, FIRST_SHA256).checkServerTrusted(FIRST, "ECDHE_ECDSA", null as Socket?)
        assertEquals(1, socketChecks)
    }

    @Test
    fun rejectionIsKeptForTheCaller() {
        val trust = PinnedTrustManager(FakeSystem(false), HOST, PORT, null)
        assertNull(trust.rejection)
        rejectionOf { trust.checkServerTrusted(FIRST, "ECDHE_ECDSA") }
        assertEquals(FIRST_SHA256, trust.rejection?.certificate?.fingerprint)
    }
}

class CertificatePinsTest {
    private val shown = ServerCertificate.of(HOST, PORT, FIRST[0])

    @Test
    fun pinIsForThatServerAndPortOnly() {
        val pins = CertificatePins.EMPTY.with(shown)
        assertEquals(FIRST_SHA256, pins.pinFor(HOST, PORT))
        assertNull(pins.pinFor(HOST, 8443))
        assertNull(pins.pinFor("192.168.1.11", PORT))
    }

    @Test
    fun hostNameCaseDoesNotMatter() {
        val pins = CertificatePins.EMPTY.with(ServerCertificate("Cloud.Home", PORT, FIRST_SHA256, "", 0, 0))
        assertEquals(FIRST_SHA256, pins.pinFor("cloud.home", PORT))
    }

    @Test
    fun trustingAgainReplacesThePinOfThatPort() {
        val pins = CertificatePins.EMPTY.with(shown).with(ServerCertificate.of(HOST, PORT, SECOND[0]))
        assertEquals(SECOND_SHA256, pins.pinFor(HOST, PORT))
        assertEquals(1, pins.all.size)
    }

    @Test
    fun encodedPinsReadBack() {
        val pins = CertificatePins.EMPTY.with(shown).with(ServerCertificate("fd00::1", 8443, SECOND_SHA256, "", 0, 0))
        assertEquals(pins, CertificatePins.parse(pins.encode()))
    }

    @Test
    fun brokenLinesAreSkipped() {
        assertEquals(CertificatePins.EMPTY, CertificatePins.parse("nonsense\n\nhost notaport AB"))
        assertEquals(CertificatePins.EMPTY, CertificatePins.parse(null))
    }

    @Test
    fun anotherServerKeepsOnlyItsOwnPins() {
        val pins = CertificatePins.EMPTY.with(shown).with(ServerCertificate("192.168.1.11", PORT, SECOND_SHA256, "", 0, 0))
        val kept = pins.onlyHost("192.168.1.11")
        assertNull(kept.pinFor(HOST, PORT))
        assertEquals(SECOND_SHA256, kept.pinFor("192.168.1.11", PORT))
    }
}
