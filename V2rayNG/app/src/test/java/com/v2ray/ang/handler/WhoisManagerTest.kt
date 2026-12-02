package com.v2ray.ang.handler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhoisManagerTest {

    /**
     * IANA answers `pro` with an empty `refer:`/`whois:` line. The old pattern used `\s*` before
     * the host, which matched the newlines and captured "domain" from the next line, so every
     * lookup for such a TLD tried to query the host "domain".
     */
    @Test
    fun emptyReferralValueDoesNotCaptureNextLineKey() {
        val response = """
            % IANA WHOIS server
            % This query returned 1 object

            refer:        

            domain:       PRO

            organisation: Identity Digital Limited
            whois:        

            status:       ACTIVE
        """.trimIndent()

        assertNull(WhoisManager.referralServerForTest(response))
    }

    @Test
    fun parsesRegularIanaReferral() {
        val response = """
            domain:       COM

            organisation: VeriSign Global Registry Services
            refer:        whois.verisign-grs.com

            status:       ACTIVE
        """.trimIndent()

        assertEquals("whois.verisign-grs.com", WhoisManager.referralServerForTest(response))
    }

    @Test
    fun parsesArinAndRegistrarReferrals() {
        assertEquals(
            "whois.ripe.net",
            WhoisManager.referralServerForTest("ReferralServer: whois://whois.ripe.net:43\n")
        )
        assertEquals(
            "whois.namecheap.com",
            WhoisManager.referralServerForTest("   Registrar WHOIS Server: whois.namecheap.com\n")
        )
    }

    @Test
    fun ignoresProseAndBareWords() {
        assertNull(WhoisManager.referralServerForTest("This registry uses whois servers\n"))
        assertNull(WhoisManager.referralServerForTest("whois: whois.iana.org\n"))
    }

    @Test
    fun recognizesUsefulDomainAnswer() {
        val answer = """
            Domain Name: EXAMPLE.COM
            Registry Domain ID: 2336799_DOMAIN_COM-VRSN
            Registrar WHOIS Server: whois.iana.org
        """.trimIndent()

        assertTrue(WhoisManager.isUsefulForTest(answer, "example.com"))
        assertFalse(WhoisManager.isUsefulForTest("domain:       PRO\nstatus: ACTIVE", "example.com"))
    }
}
