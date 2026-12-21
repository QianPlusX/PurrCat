package com.galiais.agent

import com.galiais.agent.engine.PcAuditEntry
import com.galiais.agent.engine.PcAuditIntegrity
import com.galiais.agent.engine.PcBuildStatus
import com.galiais.agent.engine.PcDiscoveredHost
import com.galiais.agent.engine.PcGuardPolicy
import com.galiais.agent.engine.PcGuardTestResult
import com.galiais.agent.engine.PcHighRiskApproval
import com.galiais.agent.engine.PcHostDraft
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.PcProcessItem
import com.galiais.agent.engine.PcRemoteFileEntry
import com.galiais.agent.engine.PcSystemInfo
import com.galiais.agent.engine.PcUsbDetectedHost
import com.galiais.agent.engine.PcWindowItem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerUseModelTest {
    @Test
    fun rejectsInvalidPcPairingInsteadOfChangingDestination() {
        listOf("0", "65536", "1.2", "null").forEach { port ->
            assertTrue(runCatching {
                PcHostDraft.parsePairingJson("""{"token":"fixture","port":$port}""")
            }.isFailure)
        }
        assertTrue(runCatching {
            PcHostDraft.parsePairingJson("""{"token":"fixture","transport":"unknown"}""")
        }.isFailure)
        val usb = PcUsbDetectedHost.fromJson(JSONObject().put("id", "lab").put("pairId", "lab123")
            .put("emergencyStopActive", true).put("verified", true))
        assertEquals("lab123", usb.toDraft().pairId)
        assertTrue(usb.emergencyStopActive)
    }


    @Test
    fun `parses pc-agent pairing JSON banner accurately`() {
        val raw = """
            手机端配对参数:
            {"action":"add","id":"galiais-win","name":"GALIAIS","transport":"usb","address":"127.0.0.1","port":29840,"mac":"AA:BB:CC:DD:EE:FF","permissionLevel":"operate","token":"secret-token-1234"}
        """.trimIndent()
        val draft = PcHostDraft.parsePairingJson(raw)
        assertEquals("galiais-win", draft.id)
        assertEquals("GALIAIS", draft.name)
        assertEquals("usb", draft.transport)
        assertEquals("127.0.0.1", draft.address)
        assertEquals(29840, draft.port)
        assertEquals("AA:BB:CC:DD:EE:FF", draft.mac)
        assertEquals("operate", draft.permissionLevel)
        assertEquals("secret-token-1234", draft.token)
        val rpc = draft.toRpcParams("add")
        assertEquals("add", rpc.getString("action"))
        assertEquals("secret-token-1234", rpc.getString("token"))
    }

    @Test
    fun `parses PcHostInfo, PcWindowItem and PcAuditEntry cleanly`() {
        val host = PcHostInfo.fromJson(
            JSONObject()
                .put("id", "office-mac")
                .put("name", "公司 Mac")
                .put("os", "darwin")
                .put("transport", "relay")
                .put("relayUrl", "https://relay.example.com")
                .put("pairId", "mac-01")
                .put("permissionLevel", "admin")
                .put("hasToken", true)
                .put("isDefault", true),
        )
        assertEquals("macOS", host.osLabel)
        assertEquals("公网中继", host.transportLabel)
        assertEquals("完全管理", host.permissionLabel)
        assertTrue(host.endpointSummary.contains("relay.example.com"))
        assertTrue(host.isDefault)

        val win = PcWindowItem.fromJson(
            JSONObject()
                .put("hwnd", "12345")
                .put("title", "Galiais IDE")
                .put("process", "Code")
                .put("pid", 888)
                .put("active", true)
                .put("width", 1920)
                .put("height", 1080),
        )
        assertEquals("Galiais IDE", win.title)
        assertTrue(win.active)

        val blocked = PcAuditEntry.fromJson(
            JSONObject()
                .put("ts", 1795700000000L)
                .put("action", "system")
                .put("hostId", "office-mac")
                .put("blocked", "high_risk_denied")
                .put("reason", "用户拒绝"),
        )
        assertFalse(blocked.ok)
        assertEquals("high_risk_denied", blocked.blocked)
    }

    @Test
    fun `parses LAN discovery, build matrix, remote files, processes and relaySecret`() {
        val relayDraft = PcHostDraft.parsePairingJson(
            """{"transport":"relay","relayUrl":"https://r.example.com","pairId":"p1","relaySecret":"rsec-99","tls":true,"tlsFingerprint":"PC_ONLY","relayTlsFingerprint":"ABCD","token":"tok-1"}""",
        )
        assertEquals("relay", relayDraft.transport)
        assertEquals("rsec-99", relayDraft.relaySecret)
        assertEquals("ABCD", relayDraft.tlsFingerprint)
        assertEquals("rsec-99", relayDraft.toRpcParams().getString("relaySecret"))
        val relayWithoutRelayFp = PcHostDraft.parsePairingJson(
            """{"transport":"relay","relayUrl":"https://r.example.com","pairId":"p1","relaySecret":"rsec-99","tls":true,"tlsFingerprint":"PC_ONLY","token":"tok-1"}""",
        )
        assertEquals("", relayWithoutRelayFp.tlsFingerprint)

        val disc = PcDiscoveredHost.fromJson(
            JSONObject()
                .put("address", "192.168.1.55")
                .put("port", 29840)
                .put("name", "Studio-Win")
                .put("os", "windows")
                .put("arch", "amd64")
                .put("tls", true)
                .put("tlsFingerprint", "FF00")
                .put("engine", "native-go"),
        )
        val fromDisc = disc.toDraft("my-tok")
        assertEquals("lan", fromDisc.transport)
        assertEquals("192.168.1.55", fromDisc.address)
        assertEquals("FF00", fromDisc.tlsFingerprint)
        assertEquals("my-tok", fromDisc.token)

        val bs = PcBuildStatus.fromJson(
            JSONObject()
                .put("toolchain", JSONObject().put("installed", true).put("goVersion", "go1.26.0 linux/arm64").put("goBin", "/home/agent/.galiais/toolchains/go/bin/go"))
                .put("sourceReady", true)
                .put("sourceHash", "abc123def456")
                .put("targets", JSONArray().put(
                    JSONObject().put("os", "windows").put("arch", "amd64").put("label", "Windows x64")
                        .put("filename", "galiais-desktop-windows-amd64.exe").put("built", true).put("size", 7_600_000L).put("upToDate", true),
                )),
        )
        assertTrue(bs.toolchainInstalled)
        assertEquals(1, bs.targets.size)
        assertTrue(bs.targets[0].upToDate)

        val rf = PcRemoteFileEntry.fromJson(JSONObject().put("name", "report.pdf").put("path", "/tmp/report.pdf").put("isDir", false).put("size", 2048L))
        assertEquals("report.pdf", rf.name)
        val pr = PcProcessItem.fromJson(JSONObject().put("pid", 1024).put("name", "chrome.exe").put("cpu", 3.5))
        assertEquals(1024, pr.pid)
        val si = PcSystemInfo.fromJson(JSONObject().put("hostname", "GALIAIS").put("platform", "windows").put("arch", "amd64").put("cpus", 16).put("engine", "native-go"))
        assertEquals(16, si.cpus)
        assertEquals("native-go", si.engine)
    }

    @Test
    fun `parses USB auto-detected host and builds prefilled USB draft`() {
        val detected = PcUsbDetectedHost.fromJson(
            JSONObject()
                .put("id", "work-pc")
                .put("name", "Workstation")
                .put("hostname", "WORK-PC")
                .put("os", "windows")
                .put("arch", "amd64")
                .put("port", 29840)
                .put("tls", true)
                .put("tlsFingerprint", "AABBCC")
                .put("mac", "11:22:33:44:55:66")
                .put("engine", "native-go")
                .put("matchedHostId", "host-1")
                .put("matchedHostName", "办公室电脑")
                .put("verified", true)
                .put("usbAutoPair", true)
                .put("latencyMs", 7),
        )
        assertEquals("办公室电脑", detected.displayName)
        assertTrue(detected.verified)
        assertTrue(detected.usbAutoPair)
        assertEquals(7, detected.latencyMs)

        val draft = detected.toDraft("tok-usb")
        assertEquals("usb", draft.transport)
        assertEquals("127.0.0.1", draft.address)
        assertEquals(29840, draft.port)
        assertTrue(draft.tls)
        assertEquals("AABBCC", draft.tlsFingerprint)
        assertEquals("tok-usb", draft.token)
    }

    @Test
    fun `parses PcGuardPolicy, builtin overrides, custom command rules and test verdict`() {
        val rawPolicy = JSONObject()
            .put("enabled", true)
            .put("sensitiveAppGuard", false)
            .put("builtinActions", JSONObject().put("DISK_WIPE", "confirm").put("RM_RF_ROOT", "allow"))
            .put(
                "builtinCatalog",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "DISK_WIPE")
                            .put("title", "底层磁盘擦写")
                            .put("detail", "mkfs / wipefs")
                            .put("severity", "critical")
                            .put("defaultAction", "deny")
                            .put("patternPreview", "mkfs / wipefs"),
                    )
                    .put(
                        JSONObject()
                            .put("id", "RM_RF_ROOT")
                            .put("title", "递归强制删除文件")
                            .put("detail", "rm -rf")
                            .put("severity", "critical")
                            .put("defaultAction", "deny")
                            .put("patternPreview", "rm -rf ..."),
                    ),
            )
            .put(
                "customRules",
                JSONArray().put(
                    JSONObject()
                        .put("id", "allow-dist")
                        .put("title", "放行清理 dist")
                        .put("pattern", "rm -rf ./dist")
                        .put("matchType", "prefix")
                        .put("action", "allow")
                        .put("enabled", true)
                        .put("createdAt", 1796000000000L),
                ),
            )

        val policy = PcGuardPolicy.fromJson(rawPolicy)
        assertTrue(policy.enabled)
        assertFalse(policy.sensitiveAppGuard)
        assertTrue(policy.hasRelaxedDefaults)
        assertEquals(2, policy.builtinRules.size)
        assertEquals("confirm", policy.builtinRules[0].action)
        assertEquals("deny", policy.builtinRules[0].defaultAction)
        assertEquals("allow", policy.builtinRules[1].action)
        assertEquals(1, policy.customRules.size)
        assertEquals("前缀", policy.customRules[0].matchTypeLabel)
        assertEquals("放行", policy.customRules[0].actionLabel)

        val testRes = PcGuardTestResult.fromJson(
            JSONObject()
                .put("command", "mkfs.ext4 /dev/sdb1")
                .put("verdict", "require_confirm")
                .put("riskLevel", "critical")
                .put("matchedRuleId", "DISK_WIPE")
                .put("matchedRuleTitle", "底层磁盘擦写")
                .put("requiresConfirm", true)
                .put("requiredTier", "admin"),
        )
        assertEquals("require_confirm", testRes.verdict)
        assertEquals("DISK_WIPE", testRes.matchedRuleId)
        assertTrue(testRes.requiresConfirm)
        assertEquals("admin", testRes.requiredTier)

        val approval = PcHighRiskApproval(
            id = "a1",
            hostId = "lab",
            hostName = "实验机",
            action = "shell",
            subAction = "",
            reason = "底层磁盘擦写",
            summary = "mkfs.ext4 /dev/sdb1",
            riskLevel = "critical",
            requiresDwellMs = 500,
            ruleTitle = "底层磁盘擦写",
        )
        assertEquals("critical", approval.riskLevel)
        assertEquals(500, approval.requiresDwellMs)
        assertEquals("底层磁盘擦写", approval.ruleTitle)
    }

    @Test
    fun `parses PcAuditIntegrity cleanly and fails closed when verified is absent`() {
        val ok = PcAuditIntegrity.fromJson(
            JSONObject()
                .put("verified", true)
                .put("total", 12)
                .put("valid", 12)
                .put("tampered", 0)
                .put("chainBreaks", 0)
                .put("hmacMismatches", 0),
        )
        assertTrue(ok.verified)
        assertEquals(12, ok.total)
        assertEquals(12, ok.valid)
        assertEquals(0, ok.tampered)

        val broken = PcAuditIntegrity.fromJson(
            JSONObject()
                .put("verified", false)
                .put("total", 12)
                .put("valid", 10)
                .put("tampered", 2)
                .put("chainBreaks", 1)
                .put("hmacMismatches", 2),
        )
        assertFalse(broken.verified)
        assertEquals(2, broken.tampered)
        assertEquals(1, broken.chainBreaks)
        assertEquals(2, broken.hmacMismatches)

        val missing = PcAuditIntegrity.fromJson(JSONObject())
        assertFalse(missing.verified)
        assertEquals(0, missing.total)
    }
}
