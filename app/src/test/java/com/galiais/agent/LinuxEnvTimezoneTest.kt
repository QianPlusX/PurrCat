package com.galiais.agent

import com.galiais.agent.engine.LINUX_TIMEZONE_AUTO_TOKEN
import com.galiais.agent.engine.LINUX_TIMEZONE_MODE_CUSTOM
import com.galiais.agent.engine.LINUX_TIMEZONE_MODE_HOST
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxEnvTimezone
import com.galiais.agent.engine.LinuxRuntimeTuning
import com.galiais.agent.engine.availableLinuxTimezones
import com.galiais.agent.engine.canonicalizeLinuxTimezoneId
import com.galiais.agent.engine.formatPosixTimezoneFallback
import com.galiais.agent.engine.formatTimezoneOffsetLabel
import com.galiais.agent.engine.isKnownLinuxTimezoneId
import com.galiais.agent.engine.isValidLinuxTimezoneId
import com.galiais.agent.engine.resolveEffectiveLinuxTimezone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class LinuxEnvTimezoneTest {
    private val repo = generateSequence(File(".").canonicalFile) { it.parentFile }
        .first { File(it, "runtime/run-linux.sh").isFile }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("linux-tz-test-").toFile()
        try {
            block(dir)
        } finally {
            deleteLocalTree(dir)
        }
    }

    @Test
    fun validatesCanonicalizesAndFormatsTimezones() {
        for (valid in listOf("UTC", "Asia/Shanghai", "America/Argentina/Buenos_Aires", "Etc/GMT-8", "Europe/London")) {
            assertTrue(valid, isValidLinuxTimezoneId(valid))
            assertTrue(valid, isKnownLinuxTimezoneId(valid))
        }
        assertEquals("Asia/Kolkata", canonicalizeLinuxTimezoneId("Asia/Calcutta"))
        assertEquals("Asia/Shanghai", canonicalizeLinuxTimezoneId("Asia/Chongqing"))
        assertEquals("Asia/Ho_Chi_Minh", canonicalizeLinuxTimezoneId("Asia/Saigon"))
        assertEquals("Europe/Kyiv", canonicalizeLinuxTimezoneId("Europe/Kiev"))
        assertEquals("America/New_York", canonicalizeLinuxTimezoneId("US/Eastern"))
        assertEquals("Etc/GMT-8", canonicalizeLinuxTimezoneId("GMT+08:00"))
        assertEquals("Etc/GMT+5", canonicalizeLinuxTimezoneId("UTC-05:00"))
        assertEquals("UTC", canonicalizeLinuxTimezoneId("GMT"))

        for (bad in listOf("", "../etc/passwd", "/Asia/Shanghai", "Asia/Shanghai/", "Asia/Shanghai;id", "Asia/Shanghai\n", "a".repeat(65))) {
            assertFalse(bad, isValidLinuxTimezoneId(bad))
            assertFalse(bad, isKnownLinuxTimezoneId(bad))
        }
        assertFalse(isKnownLinuxTimezoneId("Mars/Olympus_Mons"))

        val fixedInstant = 1_766_100_000_000L // 2025-12-19 UTC (standard winter time)
        assertEquals("UTC-8", formatPosixTimezoneFallback("Asia/Shanghai", fixedInstant))
        assertEquals("UTC+08:00", formatTimezoneOffsetLabel("Asia/Shanghai", fixedInstant))
        assertEquals("UTC0", formatPosixTimezoneFallback("UTC", fixedInstant))
        assertEquals("UTC+00:00", formatTimezoneOffsetLabel("UTC", fixedInstant))
        assertEquals("UTC-5:30", formatPosixTimezoneFallback("Asia/Kolkata", fixedInstant))
        assertEquals("UTC+05:30", formatTimezoneOffsetLabel("Asia/Kolkata", fixedInstant))
        assertEquals("UTC+5", formatPosixTimezoneFallback("Etc/GMT+5", fixedInstant))
        assertEquals("UTC-05:00", formatTimezoneOffsetLabel("Etc/GMT+5", fixedInstant))

        val zones = availableLinuxTimezones(fixedInstant)
        assertTrue(zones.any { it.id == "UTC" })
        assertTrue(zones.any { it.id == "Asia/Shanghai" })
    }

    @Test
    fun tuningAndRecipePreserveTimezoneAndDegradeCorruptedInputs() {
        val defaultTuning = LinuxRuntimeTuning()
        assertEquals(LINUX_TIMEZONE_MODE_HOST, defaultTuning.timezoneMode)
        assertEquals("", defaultTuning.timezone)
        assertEquals("Asia/Shanghai", resolveEffectiveLinuxTimezone(defaultTuning, hostTzId = "Asia/Shanghai"))
        assertEquals("Asia/Kolkata", resolveEffectiveLinuxTimezone(defaultTuning, hostTzId = "Asia/Calcutta"))

        // Legacy JSON without timezone fields defaults to host alignment
        val legacy = LinuxRuntimeTuning.fromJson(JSONObject().put("defaultUser", "agent"))
        assertEquals(LINUX_TIMEZONE_MODE_HOST, legacy.timezoneMode)
        assertEquals("", legacy.timezone)

        // Corrupted saved JSON safely falls back to host mode instead of crashing load
        val corrupted = LinuxRuntimeTuning.fromJson(
            JSONObject()
                .put("timezoneMode", LINUX_TIMEZONE_MODE_CUSTOM)
                .put("timezone", "../etc/passwd"),
        )
        assertEquals(LINUX_TIMEZONE_MODE_HOST, corrupted.timezoneMode)
        assertEquals("", corrupted.timezone)

        // Explicit custom invalid timezone is rejected on normalize/save
        val invalidEnv = LinuxEnvConfig.defaultPrimary().copy(
            tuning = LinuxRuntimeTuning(timezoneMode = LINUX_TIMEZONE_MODE_CUSTOM, timezone = "Mars/Phobos"),
        )
        assertTrue(runCatching { invalidEnv.normalized() }.isFailure)

        // Valid custom timezone round-trips through JSON & portable recipe
        val customEnv = LinuxEnvConfig(
            id = "lxtz01",
            name = "Tokyo Dev",
            tuning = LinuxRuntimeTuning(timezoneMode = LINUX_TIMEZONE_MODE_CUSTOM, timezone = "Asia/Tokyo"),
        ).normalized()
        assertEquals("Asia/Tokyo", resolveEffectiveLinuxTimezone(customEnv.tuning, hostTzId = "UTC"))

        val decoded = requireNotNull(LinuxEnvConfig.fromJson(customEnv.toJson()))
        assertEquals(LINUX_TIMEZONE_MODE_CUSTOM, decoded.tuning.timezoneMode)
        assertEquals("Asia/Tokyo", decoded.tuning.timezone)

        val importedRecipe = LinuxEnvConfig.fromRecipeJson(customEnv.toRecipeJson())
        assertEquals(LINUX_TIMEZONE_MODE_CUSTOM, importedRecipe.tuning.timezoneMode)
        assertEquals("Asia/Tokyo", importedRecipe.tuning.timezone)
    }

    @Test
    fun directProotAndShellSyncUpdateEtcTimezoneAndLocaltimeSafely() = withTempDir { base ->
        val root = File(base, "lx/lxproot").apply { mkdirs() }
        val etc = File(root, "etc").apply { mkdirs() }
        val zoneDir = File(root, "usr/share/zoneinfo/Asia").apply { mkdirs() }
        File(zoneDir, "Shanghai").writeText("TZif2-shanghai")
        File(root, "usr/share/zoneinfo/UTC").writeText("TZif2-utc")

        // Pre-existing symlink in etc/timezone must be replaced without modifying external target
        val sentinel = File(base, "sentinel").apply { writeText("untouched") }
        Files.createSymbolicLink(File(etc, "timezone").toPath(), sentinel.toPath())

        assertTrue(LinuxEnvTimezone.syncProotRootfsDirect(base, root, "Asia/Shanghai"))
        assertEquals("untouched", sentinel.readText())
        assertFalse(Files.isSymbolicLink(File(etc, "timezone").toPath()))
        assertEquals("Asia/Shanghai\n", File(etc, "timezone").readText())
        assertTrue(Files.isSymbolicLink(File(etc, "localtime").toPath()))
        assertEquals("/usr/share/zoneinfo/Asia/Shanghai", Files.readSymbolicLink(File(etc, "localtime").toPath()).toString())

        // Shell sync script switches to UTC atomically
        val proc = ProcessBuilder("sh", "-c", LinuxEnvTimezone.buildRootfsSyncScript(root, "UTC"))
            .redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, proc.waitFor())
        assertEquals("UTC\n", File(etc, "timezone").readText())
        assertEquals("/usr/share/zoneinfo/UTC", Files.readSymbolicLink(File(etc, "localtime").toPath()).toString())

        // Minimal container without zoneinfo automatically hydrates real TZif2 into /usr/share/zoneinfo/<tz> and links /etc/localtime
        val bareRoot = File(base, "lx/lxbare").apply { mkdirs() }
        File(bareRoot, "etc").mkdirs()
        assertTrue(LinuxEnvTimezone.syncProotRootfsDirect(base, bareRoot, "Asia/Shanghai"))
        assertEquals("Asia/Shanghai\n", File(bareRoot, "etc/timezone").readText())
        val hydrated = File(bareRoot, "usr/share/zoneinfo/Asia/Shanghai")
        assertTrue(hydrated.isFile)
        assertEquals("TZif", String(hydrated.readBytes().copyOf(4), Charsets.US_ASCII))
        assertEquals("/usr/share/zoneinfo/Asia/Shanghai", Files.readSymbolicLink(File(bareRoot, "etc/localtime").toPath()).toString())

        // RFC 8536 minimal TZif2 builder produces valid binary for half-hour offsets too
        val kolkataTzif = LinuxEnvTimezone.buildMinimalTzif2("Asia/Kolkata", 1_766_100_000_000L)
        assertEquals("TZif2", String(kolkataTzif.copyOf(5), Charsets.US_ASCII))
        assertTrue(String(kolkataTzif, Charsets.US_ASCII).endsWith("\nUTC-5:30\n"))
    }

    @Test
    fun markersAndProotLauncherPropagateTimezoneAndAllowUserOverride() = withTempDir { base ->
        LinuxEnvTimezone.writeEnvTimezoneMarker(base, "default", LinuxRuntimeTuning(), hostTzId = "Asia/Shanghai")
        val hostLines = File(base, "lx-tz-host").readLines()
        assertEquals("Asia/Shanghai", hostLines[0])
        assertEquals("UTC-8", hostLines[1])
        val defaultLines = File(base, "lx-tz-default").readLines()
        assertEquals(LINUX_TIMEZONE_AUTO_TOKEN, defaultLines[0])

        val nlib = File(base, "nlib").apply { mkdirs() }
        File(base, "proot-guest").mkdirs()
        File(base, "proot-archives").mkdirs()
        for (bin in listOf("libproot.so", "libproot-loader.so", "libbin_node.so")) {
            val f = File(nlib, bin)
            f.writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\"\n")
            f.setExecutable(true)
        }

        fun runProot(envId: String, root: File, extraEnv: Map<String, String> = emptyMap()): List<String> {
            val pb = ProcessBuilder("sh", File(repo, "runtime/run-proot.sh").absolutePath, "/bin/true")
                .redirectErrorStream(true)
            pb.environment().apply {
                clear()
                put("PATH", System.getenv("PATH") ?: "/usr/bin:/bin")
                put("HOME", base.absolutePath)
                put("GALIAIS_APP_FILES", base.absolutePath)
                put("GALIAIS_APP_CACHE", base.absolutePath)
                put("GALIAIS_NATIVE_LIB", nlib.absolutePath)
                put("GALIAIS_ENV_ROOT", root.absolutePath)
                put("GALIAIS_ENV_ID", envId)
                put("GALIAIS_PROOT_NO_SECCOMP", "1")
                putAll(extraEnv)
            }
            val p = pb.start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            assertEquals(out, 0, p.waitFor())
            return out.lines()
        }

        // 1. Container with tzdata: syncs /etc/localtime & /etc/timezone from lx-tz-host (via AUTO) and does not pin TZ=
        val fullRoot = File(base, "lx/lxfull").apply { mkdirs() }
        File(fullRoot, ".galiais-ready").writeText("1\n")
        File(fullRoot, "etc").mkdirs()
        File(fullRoot, "usr/share/zoneinfo/Asia").apply { mkdirs() }
        File(fullRoot, "usr/share/zoneinfo/Asia/Shanghai").writeText("TZif2")
        LinuxEnvTimezone.writeEnvTimezoneMarker(base, "lxfull", LinuxRuntimeTuning(), hostTzId = "Asia/Shanghai")
        val fullArgs = runProot("lxfull", fullRoot)
        assertEquals("Asia/Shanghai\n", File(fullRoot, "etc/timezone").readText())
        assertEquals("/usr/share/zoneinfo/Asia/Shanghai", Files.readSymbolicLink(File(fullRoot, "etc/localtime").toPath()).toString())
        assertFalse("TZ should stay unset when /etc/localtime is aligned", fullArgs.any { it.startsWith("TZ=") })

        // 2. Minimal container without tzdata: sets POSIX TZ=UTC-8 before user env file so explicit user TZ wins
        val alpineRoot = File(base, "lx/lxalp").apply { mkdirs() }
        File(alpineRoot, ".galiais-ready").writeText("1\n")
        File(alpineRoot, "etc").mkdirs()
        val userEnvFile = File(base, "lx-env-lxalp.env").apply { writeText("TZ=Europe/London\n") }
        val alpArgs = runProot(
            "lxalp",
            alpineRoot,
            mapOf(
                "GALIAIS_ENV_TZ" to "Asia/Shanghai",
                "GALIAIS_ENV_TZ_POSIX" to "UTC-8",
                "GALIAIS_USER_ENV_FILE" to userEnvFile.absolutePath,
            ),
        )
        assertEquals("Asia/Shanghai\n", File(alpineRoot, "etc/timezone").readText())
        val fallbackIdx = alpArgs.indexOf("TZ=UTC-8")
        val userIdx = alpArgs.indexOf("TZ=Europe/London")
        assertTrue("Expected TZ=UTC-8 fallback in $alpArgs", fallbackIdx >= 0)
        assertTrue("Expected user TZ override after fallback in $alpArgs", userIdx > fallbackIdx)

        // 3. Invalid traversal TZ is ignored safely
        val badRoot = File(base, "lx/lxbad").apply { mkdirs() }
        File(badRoot, ".galiais-ready").writeText("1\n")
        File(badRoot, "etc").mkdirs()
        val badArgs = runProot("lxbad", badRoot, mapOf("GALIAIS_ENV_TZ" to "../etc/passwd"))
        assertFalse(File(badRoot, "etc/timezone").exists())
        assertFalse(badArgs.any { it.startsWith("TZ=") })

        // 4. Both launcher scripts pass strict POSIX syntax check
        for (script in listOf("runtime/run-linux.sh", "runtime/run-proot.sh")) {
            val check = ProcessBuilder("sh", "-n", File(repo, script).absolutePath).redirectErrorStream(true).start()
            val diag = check.inputStream.bufferedReader().use { it.readText() }
            assertEquals("$script syntax error: $diag", 0, check.waitFor())
        }
    }
}
