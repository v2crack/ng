package com.v2ray.ang.handler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Dumps the argv the probe would build for every shipped ByeByeDPI strategy.
 *
 * The native proxy cannot run in a JVM test, so this writes the exact command lines produced by
 * the real parser to a file; a host-side script then feeds them to the compiled binary. That makes
 * the "every strategy is accepted" claim verifiable against the actual code path, not a reimplementation.
 */
class ByeDpiProbeArgvDumpTest {
    @Test fun dumpsProbeArgvForEveryShippedStrategy() {
        val lines = javaClass.classLoader!!.getResourceAsStream("byebyedpi_strategies.list")!!
            .bufferedReader().readLines().filter { it.isNotBlank() }
        val resolve: (String) -> List<String> = { name ->
            val stream = javaClass.classLoader!!.getResourceAsStream("byedpi-lists/$name.sites")
            stream?.bufferedReader()?.use { ByeDpiArguments.parseDomains(it.readText()) } ?: emptyList()
        }
        val out = File("build/byedpi-probe-argv.txt")
        out.parentFile?.mkdirs()
        out.bufferedWriter().use { writer ->
            lines.forEach { line ->
                // Exactly the pipeline ByeDpiProbeService runs before starting the proxy.
                val stored = ByeDpiArguments.parse(line)
                val withSni = ByeDpiArguments.substituteSni(stored, "youtube.com")
                val argv = ByeDpiArguments.expandLists(withSni, resolve)
                // No placeholder may survive into the argv the native proxy receives.
                assertTrue("placeholder left in $argv", argv.none { it.contains("{sni}") || it.contains("{list:") })
                writer.write(argv.joinToString("\u0000"))
                writer.newLine()
            }
        }
        assertEquals(lines.size, out.readLines().count { it.isNotBlank() })
    }
}
