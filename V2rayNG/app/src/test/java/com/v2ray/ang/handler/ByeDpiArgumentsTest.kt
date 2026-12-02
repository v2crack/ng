package com.v2ray.ang.handler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ByeDpiArgumentsTest {
    @Test fun parsesQuotedArgumentsWithoutShell() {
        assertEquals(listOf("--hosts", ":example.org other.org", "--split", "1+s"),
            ByeDpiArguments.parse("--hosts ':example.org other.org' --split 1+s"))
        assertEquals(listOf("\$(id)", ";"), ByeDpiArguments.parse("\$(id) ;"))
    }

    @Test fun parsesPastedMultilineArguments() {
        assertEquals(listOf("--split", "1+s", "--fake", "1"),
            ByeDpiArguments.parse("--split 1+s\r\n\t--fake 1"))
    }

    @Test fun roundTripsQuotesAndBackslashes() {
        val original = listOf("--fake-data", ":a'b\\c", "--fake", "-1")
        assertEquals(original, ByeDpiArguments.parse(ByeDpiArguments.format(original)))
    }

    @Test fun rejectsReservedOptionsAndAttachedValues() {
        listOf("--protect-path=/x", "--daemon", "--dae", "--prote=/tmp/s", "--pidfile=/tmp/a", "-w/tmp/a", "--transparent", "--listen-unix=/tmp/s", "--listen-u=/tmp/s", "--no-udp", "--http-connect", "--connect-to=example.org:443", "--cache-dump=/tmp/a", "--cache-file=/tmp/a", "-Cexample.org:443", "-y/tmp/a", "-U", "-G", "-i0.0.0.0", "-p1080", "-P/tmp/x", "-D", "-E").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { ByeDpiArguments.parse(it) }
        }
    }

    /**
     * A cluster starting with a flag that takes no value can hide a service-owned switch:
     * getopt reads `-Fp30004` as `-F -p 30004`, which would move the listener.
     */
    @Test fun rejectsReservedShortOptionInsideCluster() {
        listOf("-Fp30004", "-Np1080", "-UE", "-FU", "-Yp1").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { ByeDpiArguments.parse(it) }
        }
        // Once an option that takes a value is met, the rest is that value, not more flags.
        assertEquals(listOf("-c512p30003"), ByeDpiArguments.parse("-c512p30003"))
        assertEquals(listOf("-Kt,h"), ByeDpiArguments.parse("-Kt,h"))
    }

    @Test fun rejectsMalformedInput() {
        listOf("", "''", "'unterminated", "abc\\", "a\u0000b").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { ByeDpiArguments.parse(it) }
        }
    }

    /** A listener address from a pasted command is dropped, never honoured: the service binds it. */
    @Test fun dropsListenerAddressFromPastedCommand() {
        assertEquals(listOf("-s1+s", "-d1+s", "--fake", "1"),
            ByeDpiArguments.parse("--ip 127.0.0.1 --port 10080 -s1+s -d1+s --fake 1"))
        assertEquals(listOf("-s1+s"), ByeDpiArguments.parse("--ip=127.0.0.1 --port=10080 -s1+s"))
        assertEquals(listOf("-s1+s"), ByeDpiArguments.parse("-i 0.0.0.0 -p 1080 -s1+s"))
        // Attached form, exactly as ByeByeDPI's own settings screen writes it.
        assertEquals(listOf("-s1+s", "-d1+s"), ByeDpiArguments.parse("-i127.0.0.1 -p10080 -s1+s -d1+s"))
        // The listener flag without a value leaves nothing usable behind.
        assertThrows("--port", IllegalArgumentException::class.java) { ByeDpiArguments.parse("--port") }
    }

    /** ByeByeDPI commands are pasted with the binary name, which this app supplies itself. */
    @Test fun dropsExecutableNameFromPastedCommand() {
        assertEquals(listOf("-s1+s"), ByeDpiArguments.parse("ciadpi -s1+s"))
        assertEquals(listOf("-s1+s"), ByeDpiArguments.parse("/data/local/tmp/ciadpi -s1+s"))
        // A bare executable name leaves nothing to run.
        assertThrows("ciadpi", IllegalArgumentException::class.java) { ByeDpiArguments.parse("ciadpi") }
    }

    @Test fun acceptsByeByeDpiStrategySyntax() {
        assertEquals(
            listOf("-d1", "-s1+s", "-a1", "-At,r,s,c", "-r1+s", "-S", "-a1"),
            ByeDpiArguments.parse("-d1 -s1+s -a1 -At,r,s,c -r1+s -S -a1"))
        // The SNI placeholder survives storage and is substituted at probe time.
        assertEquals(listOf("-n", "{sni}", "-Qr", "-f-1"),
            ByeDpiArguments.parse("-n {sni} -Qr -f-1"))
        assertEquals(listOf("-n", "{sni}"), ByeDpiArguments.parse(ByeDpiArguments.format(listOf("-n", "{sni}"))))
    }

    /**
     * getopt accepts the attached spellings too, so the placeholder must be replaced inside a token
     * and not only when it stands alone.
     */
    @Test fun substitutesSniInEverySpelling() {
        assertEquals(listOf("-n", "example.com"), ByeDpiArguments.substituteSni(listOf("-n", "{sni}"), "example.com"))
        assertEquals(listOf("-nexample.com"), ByeDpiArguments.substituteSni(listOf("-n{sni}"), "example.com"))
        assertEquals(listOf("--fake-sni=example.com"),
            ByeDpiArguments.substituteSni(listOf("--fake-sni={sni}"), "example.com"))
        // getopt keeps the equals sign as part of the value for a short option, so it must go:
        // otherwise the fake ClientHello would carry "=example.com" as the SNI.
        assertEquals(listOf("-nexample.com"), ByeDpiArguments.substituteSni(listOf("-n={sni}"), "example.com"))
        // A real connection has no site under test, so the decoy default is used.
        assertEquals(listOf("-n", ByeDpiArguments.DEFAULT_SNI), ByeDpiArguments.substituteSni(listOf("-n", "{sni}"), null))
        // A token without the placeholder is left exactly as it was.
        assertEquals(listOf("-s1+s"), ByeDpiArguments.substituteSni(listOf("-s1+s"), "example.com"))
        // Only tokens carrying the placeholder are touched.
        assertEquals(listOf("-x=2"), ByeDpiArguments.substituteSni(listOf("-x=2"), "example.com"))
    }

    /** Domain list placeholders are stored as-is and expanded at launch time. */
    @Test fun acceptsDomainListPlaceholder() {
        assertEquals(listOf("-H", "{list:youtube}", "-s1+s"),
            ByeDpiArguments.parse("-H {list:youtube} -s1+s"))
        assertEquals(listOf("-H:{list:youtube}", "-d1+s"),
            ByeDpiArguments.parse("-H:{list:youtube} -d1+s"))
        // A name that could escape the bundled list directory is refused.
        assertThrows("{list:../secret}", IllegalArgumentException::class.java) {
            ByeDpiArguments.parse("-H {list:../secret}")
        }
    }

    /**
     * The lone placeholder becomes `:domains`, because upstream reads a leading-colon value as the
     * inline host string and anything else as a file name that does not exist.
     */
    @Test fun expandsDomainListIntoInlineHostString() {
        val resolve = { name: String -> if (name == "youtube") listOf("youtu.be", "youtube.com") else emptyList() }
        assertEquals(listOf(":youtu.be youtube.com"),
            ByeDpiArguments.expandLists(listOf("{list:youtube}"), resolve))
        // Attached to the option, the value replaces only the placeholder.
        assertEquals(listOf("-H:youtu.be youtube.com", "-s1+s"),
            ByeDpiArguments.expandLists(listOf("-H:{list:youtube}", "-s1+s"), resolve))
        // Glued straight to the option, the colon has to be supplied or upstream reads a file name.
        assertEquals(listOf("-H:youtu.be youtube.com"),
            ByeDpiArguments.expandLists(listOf("-H{list:youtube}"), resolve))
        assertEquals(listOf("--hosts=:youtu.be youtube.com"),
            ByeDpiArguments.expandLists(listOf("--hosts={list:youtube}"), resolve))
        // getopt hands `-H=x` over as the value `=x`, and no spelling of that form is an inline
        // string, so the equals sign is dropped rather than passed on.
        assertEquals(listOf("-H:youtu.be youtube.com"),
            ByeDpiArguments.expandLists(listOf("-H={list:youtube}"), resolve))
        // Two lists in one value are both expanded.
        val two = { name: String -> if (name == "youtube") listOf("youtu.be") else listOf("discord.com") }
        assertEquals(listOf("-H:youtu.be discord.com"),
            ByeDpiArguments.expandLists(listOf("-H:{list:youtube} {list:discord}"), two))
        // An unknown name must fail loudly: an empty host list would change what the strategy hits.
        assertThrows("unknown_list:nope", IllegalArgumentException::class.java) {
            ByeDpiArguments.expandLists(listOf("{list:nope}"), resolve)
        }
    }

    @Test fun parsesDomainListFileContent() {
        assertEquals(listOf("youtu.be", "youtube.com"),
            ByeDpiArguments.parseDomains("youtu.be\n\nyoutube.com\n   \n"))
        // A line with a space is not a domain and would corrupt the inline host string.
        assertEquals(listOf("a.com"), ByeDpiArguments.parseDomains("a.com\nb c.com"))
    }

    /** The bundled lists must really be present and usable, not just referenced. */
    @Test fun bundlesUsableDomainLists() {
        val expected = listOf("cloudflare", "discord", "general", "googlevideo", "social", "telegram", "turkiye", "youtube")
        expected.forEach { name ->
            val stream = javaClass.classLoader!!.getResourceAsStream("byedpi-lists/$name.sites")
                ?: error("missing bundled list: $name")
            val domains = ByeDpiArguments.parseDomains(stream.bufferedReader().readText())
            assertEquals(name, true, domains.isNotEmpty())
        }
    }

    /** Storage writes formatted argv, so a list placeholder has to survive that round trip. */
    @Test fun roundTripsDomainListPlaceholdersThroughStorage() {
        listOf(
            listOf("-H", "{list:youtube}", "-s1+s"),
            listOf("-H:{list:telegram}", "-d1+s", "-a1", "-At,r,s,c"),
            listOf("-n", "{sni}", "-H", "{list:discord}")
        ).forEach { original ->
            assertEquals(original, ByeDpiArguments.parse(ByeDpiArguments.format(original)))
        }
    }

    /**
     * ByeByeDPI's own id for that list carries an umlaut, so the pasted spelling must resolve to
     * the file bundled here, whose name is plain ASCII.
     */
    @Test fun acceptsTurkishListSpelling() {
        assertEquals(listOf("-H", "{list:türkiye}"), ByeDpiArguments.parse("-H {list:türkiye}"))
        // Folding happens before the name reaches the asset loader, so it cannot escape the dir.
        assertThrows("{list:..%2Fsecret}", IllegalArgumentException::class.java) {
            ByeDpiArguments.parse("-H {list:..%2Fsecret}")
        }
    }

    /**
     * Every strategy shipped by ByeByeDPI must survive the editor unchanged.
     *
     * These are the commands users actually paste, so a rejection here would look like the app
     * refusing a working strategy. The list is the one bundled in ByeByeDPI's own assets.
     */
    @Test fun acceptsEveryShippedByeByeDpiStrategy() {
        val lines = javaClass.classLoader!!.getResourceAsStream("byebyedpi_strategies.list")!!
            .bufferedReader().readLines().filter { it.isNotBlank() }
        assertEquals(60, lines.size)
        lines.forEach { line ->
            val parsed = ByeDpiArguments.parse(line)
            // Round-tripping is what storage and the probe both rely on.
            assertEquals(line, parsed, ByeDpiArguments.parse(ByeDpiArguments.format(parsed)))
        }
    }

    /**
     * The whole probe pipeline for one pasted ByeByeDPI command.
     *
     * This mirrors what [com.v2ray.ang.service.ByeDpiProbeService] does before starting the native
     * proxy, so a change that breaks the shape of the final argv fails here rather than on a phone.
     */
    @Test fun buildsProbeArgvForPastedByeByeDpiCommand() {
        val stored = ByeDpiArguments.parse("ciadpi --ip 127.0.0.1 --port 10080 -H:{list:youtube} -d1 -s1+s -n {sni} -a1 -At,r,s,c")
        assertEquals(listOf("-H:{list:youtube}", "-d1", "-s1+s", "-n", "{sni}", "-a1", "-At,r,s,c"), stored)

        val withSni = ByeDpiArguments.substituteSni(stored, "youtube.com")
        assertEquals(listOf("-H:{list:youtube}", "-d1", "-s1+s", "-n", "youtube.com", "-a1", "-At,r,s,c"), withSni)

        val argv = ByeDpiArguments.expandLists(withSni) { name ->
            if (name == "youtube") listOf("youtu.be", "youtube.com") else emptyList()
        }
        assertEquals(
            listOf("-H:youtu.be youtube.com", "-d1", "-s1+s", "-n", "youtube.com", "-a1", "-At,r,s,c"),
            argv)
        // The listener is never part of the strategy: the service supplies it.
        assertEquals(true, argv.none { it.startsWith("--ip") || it.startsWith("--port") })
    }
}
