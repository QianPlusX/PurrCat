package com.galiais.agent

import com.galiais.agent.engine.EnvVarEntry
import com.galiais.agent.engine.GitIdentityConfig
import com.galiais.agent.engine.LocalEnvDiscoveryResult
import com.galiais.agent.engine.PROTECTED_ENV_KEYS
import com.galiais.agent.engine.RuntimeEnvSnapshotResult
import com.galiais.agent.engine.detectEnvReferenceIssues
import com.galiais.agent.engine.envVarMirrorPartner
import com.galiais.agent.engine.findEnvVarReferences
import com.galiais.agent.engine.isSensitiveEnvKey
import com.galiais.agent.engine.previewDotEnvImport
import com.galiais.agent.engine.validateEnvEntry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvHubSuiteTest {

    @Test
    fun sensitiveEnvKeyDetectionMatchesSecretsWithoutFalsePositives() {
        val sensitive = listOf(
            "GITHUB_TOKEN", "GH_TOKEN", "OPENAI_API_KEY", "AWS_SECRET_ACCESS_KEY",
            "DATABASE_URL", "REDIS_URL", "DB_PASSWORD", "SIGNING_KEY", "CUSTOM_PAT", "API_CREDENTIAL",
        )
        sensitive.forEach { key ->
            assertTrue("Expected $key to be classified sensitive", isSensitiveEnvKey(key))
        }
        val ordinary = listOf("MONKEY", "KEYBOARD", "KEYNOTE", "GOPROXY", "TZ", "NODE_OPTIONS", "GH_HOST")
        ordinary.forEach { key ->
            assertFalse("Expected $key not to be classified sensitive", isSensitiveEnvKey(key))
        }
    }

    @Test
    fun validateEnvEntryBlocksAllProtectedKeys() {
        for (protectedKey in listOf(
            "HOME", "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES",
            "GALIAIS_DELEGATE_DISABLED", "GALIAIS_PLUGIN_CTL_SOCKET", "GALIAIS_PLUGIN_CTL_TOKEN",
        )) {
            assertTrue(protectedKey in PROTECTED_ENV_KEYS)
            val err = runCatching {
                validateEnvEntry(EnvVarEntry(id = "id1", key = protectedKey, value = "x", scope = "global"))
            }.exceptionOrNull()
            assertNotNull("Expected $protectedKey to be rejected", err)
        }
        validateEnvEntry(EnvVarEntry(id = "ok", key = "GH_TOKEN", value = "", secret = true, scope = "global"))
    }

    @Test
    fun envVarMirrorPartnerLinksGitHubTokens() {
        assertEquals("GH_TOKEN", envVarMirrorPartner("GITHUB_TOKEN"))
        assertEquals("GITHUB_TOKEN", envVarMirrorPartner("GH_TOKEN"))
        assertNull(envVarMirrorPartner("GOPROXY"))
    }

    @Test
    fun findEnvVarReferencesRespectsEscapesAndSecretMode() {
        assertEquals(
            listOf("BASE_URL", "API_VER"),
            findEnvVarReferences("\${BASE_URL}/\$API_VER/\\\$LITERAL/\\\${ESC}"),
        )
        // Secret values ignore bare $password tokens and only resolve explicit ${VAR}
        assertEquals(
            listOf("API_HOST"),
            findEnvVarReferences("p\$ss\$123@\${API_HOST}/\\\${SKIP}", secret = true),
        )
    }

    @Test
    fun detectEnvReferenceIssuesFindsCyclesAndMissingRefs() {
        val existing = listOf(
            EnvVarEntry(id = "1", key = "BASE_URL", value = "https://example.com", scope = "global"),
            EnvVarEntry(id = "2", key = "CYCLE_B", value = "\${CYCLE_A}", scope = "global"),
        )
        // Valid reference + system HOME has zero issues
        assertTrue(
            detectEnvReferenceIssues(existing, null, "API_URL", "\${BASE_URL}/\$HOME", "global").isEmpty(),
        )
        // Self-reference
        val selfIssues = detectEnvReferenceIssues(existing, null, "SELF_VAR", "\${SELF_VAR}/x", "global")
        assertTrue(selfIssues.any { "引用了自身" in it })
        // Mutual cycle
        val cycleIssues = detectEnvReferenceIssues(existing, null, "CYCLE_A", "\${CYCLE_B}", "global")
        assertTrue(cycleIssues.any { "循环引用" in it })
        // Undefined managed var warning
        val missingIssues = detectEnvReferenceIssues(existing, null, "NEW_VAR", "\${UNKNOWN_HOST}/v1", "global")
        assertTrue(missingIssues.any { "UNKNOWN_HOST" in it })
    }

    @Test
    fun previewDotEnvImportCountsAddedUpdatedSecretsAndErrors() {
        val existing = listOf(
            EnvVarEntry(id = "1", key = "GH_HOST", value = "github.com", scope = "global"),
        )
        val ok = previewDotEnvImport(
            raw = "export GH_HOST=ghe.corp\nGITHUB_TOKEN=ghp_abc\nTZ=Asia/Shanghai",
            existing = existing,
            scopeTag = "global",
            autoSecret = true,
        )
        assertNull(ok.error)
        assertEquals(3, ok.total)
        assertEquals(2, ok.added)
        assertEquals(1, ok.updated)
        assertEquals(1, ok.secretCount)

        val badProtected = previewDotEnvImport("LD_PRELOAD=/tmp/x.so", existing, "global", true)
        assertNotNull(badProtected.error)
    }

    @Test
    fun gitIdentityConfigRoundTripsSigningFieldsAndLegacyJson() {
        val full = GitIdentityConfig(
            userName = "Alice",
            userEmail = "alice@example.com",
            defaultBranch = "main",
            autoCrlf = "input",
            signingKey = "~/.ssh/id_ed25519.pub",
            gpgFormat = "ssh",
            commitGpgSign = "true",
        )
        val parsed = GitIdentityConfig.fromJson(full.toJson())
        assertEquals(full, parsed)
        assertFalse(parsed.isEmpty)

        val legacy = GitIdentityConfig.fromJson(JSONObject().put("userName", "Bob"))
        assertEquals("Bob", legacy.userName)
        assertEquals("", legacy.signingKey)
        assertEquals("", legacy.gpgFormat)
        assertEquals("", legacy.commitGpgSign)
        assertTrue(GitIdentityConfig().isEmpty)
    }

    @Test
    fun runtimeSnapshotAndLocalDiscoveryJsonParsing() {
        val snapJson = JSONObject()
            .put(
                "entries",
                JSONArray().put(
                    JSONObject()
                        .put("key", "GH_TOKEN")
                        .put("value", "••••••••")
                        .put("masked", true)
                        .put("source", "local_file")
                        .put("sourceDetail", "github.env")
                        .put("overridden", true)
                        .put("overriddenFrom", "toolchain"),
                ),
            )
            .put(
                "pathEntries",
                JSONArray()
                    .put(JSONObject().put("dir", "/home/agent/.local/bin").put("exists", true).put("source", "user"))
                    .put(JSONObject().put("dir", "/missing").put("exists", false).put("source", "system")),
            )
            .put(
                "summary",
                JSONObject()
                    .put("total", 1)
                    .put("localFile", 1)
                    .put("secretCount", 1)
                    .put("overriddenCount", 1),
            )
        val snap = RuntimeEnvSnapshotResult.fromJson(snapJson)
        assertEquals(1, snap.entries.size)
        assertEquals("local_file", snap.entries[0].source)
        assertEquals("github.env", snap.entries[0].sourceDetail)
        assertTrue(snap.entries[0].overridden)
        assertEquals(2, snap.pathEntries.size)
        assertTrue(snap.pathEntries[0].exists)
        assertFalse(snap.pathEntries[1].exists)
        assertEquals(1, snap.summary.localFile)

        val discJson = JSONObject()
            .put(
                "files",
                JSONArray().put(
                    JSONObject()
                        .put("name", "github.env")
                        .put("path", "/home/agent/.galiais/github.env")
                        .put("trusted", true)
                        .put(
                            "vars",
                            JSONArray().put(
                                JSONObject()
                                    .put("key", "GH_TOKEN")
                                    .put("secret", true)
                                    .put("preview", "••••••••")
                                    .put("alreadyManaged", false),
                            ),
                        ),
                ),
            )
            .put("git", JSONObject().put("userName", "Alice").put("gpgFormat", "ssh"))
        val disc = LocalEnvDiscoveryResult.fromJson(discJson)
        assertEquals(1, disc.files.size)
        assertEquals("github.env", disc.files[0].name)
        assertEquals("GH_TOKEN", disc.files[0].vars[0].key)
        assertEquals("ssh", disc.git.gpgFormat)
    }

    @Test
    fun envVarMirrorPartnerSupportsGitHubDualSync() {
        assertEquals("GH_TOKEN", envVarMirrorPartner("GITHUB_TOKEN"))
        assertEquals("GITHUB_TOKEN", envVarMirrorPartner("GH_TOKEN"))
        assertNull(envVarMirrorPartner("OPENAI_API_KEY"))
    }
}
