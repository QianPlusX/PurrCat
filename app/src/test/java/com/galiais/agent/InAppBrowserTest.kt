package com.galiais.agent

import com.galiais.agent.engine.browser.*
import com.galiais.agent.engine.isSyntheticNonUserTimelineMessage
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InAppBrowserTest {
    @Test
    fun urlNormalizationDetectsVmPortsAndBlocksDangerousSchemes() {
        val barePort = InAppBrowserPromptFormatter.normalizeInput("5173")
        assertNull(barePort.error)
        assertEquals(5173, barePort.vmPort)
        assertEquals("http://localhost:5173/", barePort.displayUrl)

        val localhostPath = InAppBrowserPromptFormatter.normalizeInput("http://127.0.0.1:3000/dashboard?x=1")
        assertNull(localhostPath.error)
        assertEquals(3000, localhostPath.vmPort)
        assertEquals("/dashboard?x=1", localhostPath.vmPath)
        assertEquals("http", localhostPath.scheme)

        val httpsLocalhost = InAppBrowserPromptFormatter.normalizeInput("https://localhost:8443?a=1#frag")
        assertNull(httpsLocalhost.error)
        assertEquals(8443, httpsLocalhost.vmPort)
        assertEquals("https", httpsLocalhost.scheme)
        assertEquals("/?a=1#frag", httpsLocalhost.vmPath)

        // Bare port shorthand is omnibox-only; agent URL validation rejects it
        val bareAgent = InAppBrowserPromptFormatter.normalizeInput("5173", allowSearchFallback = false)
        assertNotNull(bareAgent.error)

        val domain = InAppBrowserPromptFormatter.normalizeInput("example.com/docs")
        assertNull(domain.error)
        assertEquals("https://example.com/docs", domain.url)

        val query = InAppBrowserPromptFormatter.normalizeInput("purrcat webmcp spec")
        assertNull(query.error)
        assertTrue(query.url.startsWith("https://"))

        assertTrue(InAppBrowserPromptFormatter.isSafeNavigationUrl("about:blank"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("localhost"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("localhost."))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("sub.localhost"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("127.0.1.1"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("127.1"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("0x7f000001"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("2130706433"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("0177.0.0.1"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("[::1]"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("[::]"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("[0:0:0:0:0:0:0:1]"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("[::ffff:127.0.0.1]"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("[::ffff:7f00:1]"))
        assertTrue(InAppBrowserPromptFormatter.isLoopbackHost("169.254.169.254"))
        assertFalse(InAppBrowserPromptFormatter.isLoopbackHost("example.com"))
        assertFalse(InAppBrowserPromptFormatter.isLoopbackHost("8.8.8.8"))

        for (bad in listOf("file:///etc/passwd", "javascript:alert(1)", "content://sms/inbox", "data:text/html,<h1>x</h1>", "about:srcdoc", "about:config", "blob:https://example.com/1")) {
            val res = InAppBrowserPromptFormatter.normalizeInput(bad)
            assertNotNull("Expected blocked scheme for $bad", res.error)
            assertFalse(InAppBrowserPromptFormatter.isSafeNavigationUrl(bad))
        }
    }

    @Test
    fun annotationsAndDesignChangesSerializeCleanlyWithRedaction() {
        val ann = BrowserAnnotation(
            id = "a1",
            number = 1,
            kind = BrowserAnnotationKind.ELEMENT,
            pageUrl = "http://localhost:5173/",
            title = "Dashboard",
            comment = "把主按钮颜色加深一点",
            selector = "#cta-btn",
            elementPath = "body > main > button#cta-btn",
            role = "button",
            name = "Get Started",
            tag = "button",
            frameworkHint = "React<HeroCta>",
            rect = BrowserRect(24, 180, 140, 44),
            xPercent = 25.0,
            yPercent = 30.0,
        )
        val design = BrowserDesignChange(
            id = "d1",
            pageUrl = "http://localhost:5173/",
            tag = "button",
            selector = "#cta-btn",
            elementPath = "body > main > button#cta-btn",
            computedStyles = mapOf("background-color" to "#2563eb", "border-radius" to "8px"),
            styles = mapOf("background-color" to "#1d4ed8", "border-radius" to "14px"),
            originalText = "Get Started",
            editedText = "立即体验",
            canEditText = true,
            note = "增大圆角并改中文文案",
        )
        assertEquals(3, design.adjustmentCount)
        val tab = BrowserTab(
            id = "tab-1",
            url = "http://localhost:5173/",
            displayUrl = "http://localhost:5173/",
            title = "Dashboard",
            annotations = listOf(ann),
            designChanges = listOf(design),
            consoleLogs = listOf(BrowserConsoleEntry("c1", "error", "Failed Bearer secret_token_123456789")),
        )
        val prompt = InAppBrowserPromptFormatter.formatAnnotationsPrompt(tab, "请按批注更新前端源码")
        assertTrue(prompt.contains("<browser-annotations"))
        assertTrue(prompt.contains("Selector: `#cta-btn`"))
        assertTrue(prompt.contains("Component: `React<HeroCta>`"))
        assertTrue(prompt.contains("`background-color`: `#2563eb` -> `#1d4ed8`"))
        assertTrue(prompt.contains("""Text Change: "Get Started" -> "立即体验""""))
        assertTrue(prompt.contains("把主按钮颜色加深一点"))

        val mention = InAppBrowserPromptFormatter.formatTabMention(tab)
        assertTrue(mention.contains("Tab ID: tab-1"))
        assertTrue(mention.contains("[REDACTED]"))
        assertFalse(mention.contains("secret_token_123456789"))
    }

    @Test
    fun headersAreRedactedBeforeTruncation() {
        val redacted = InAppBrowserPromptFormatter.redactHeaders(
            mapOf(
                "Authorization" to "Bearer eyJhbGciOiJIUzI1NiJ9.payload123456.sig12345",
                "Cookie" to "session=abc123",
                "X-Custom" to "ok",
            ),
        )
        assertEquals("[REDACTED]", redacted["Authorization"])
        assertEquals("[REDACTED]", redacted["Cookie"])
        assertEquals("ok", redacted["X-Custom"])
    }

    @Test
    fun storeRoundTripsAndEnforcesBoundsAndSafeSchemes() {
        val dir = Files.createTempDirectory("purrcat-browser-store").toFile()
        try {
            val store = InAppBrowserStore(dir)
            val snap = InAppBrowserStore.Snapshot(
                bookmarks = listOf(
                    BrowserBookmark("b1", "Local", "http://localhost:5173", "开发"),
                    BrowserBookmark("b2", "Bad", "javascript:alert(1)", "恶"),
                ),
                history = listOf(BrowserHistoryEntry("h1", "https://example.com", "Example", 1000L)),
                downloads = listOf(
                    BrowserDownloadItem("dl1", "report.pdf", "https://example.com/r.pdf", "application/pdf", File(dir, "downloads/r.pdf").absolutePath, 100, 50, "downloading"),
                    BrowserDownloadItem("dl2", "evil.bin", "https://example.com/e.bin", "application/octet-stream", "/etc/passwd", 100, 100, "completed"),
                ),
                preferences = BrowserPreferences(showBookmarksBar = true, defaultDesktopUa = true, followAppDarkTheme = false),
            )
            store.save(snap)
            val loaded = store.load()
            assertEquals(1, loaded.bookmarks.size)
            assertEquals("Local", loaded.bookmarks[0].title)
            assertEquals(1, loaded.history.size)
            // Interrupted downloads recover to failed state and out-of-sandbox paths are stripped
            assertEquals(2, loaded.downloads.size)
            assertEquals("dl1", loaded.downloads[0].id)
            assertEquals("failed", loaded.downloads[0].status)
            assertTrue(loaded.downloads[0].localPath.endsWith("r.pdf"))
            assertEquals("dl2", loaded.downloads[1].id)
            assertEquals("", loaded.downloads[1].localPath)
            assertTrue(loaded.preferences.showBookmarksBar)
            assertTrue(loaded.preferences.defaultDesktopUa)
            assertFalse(loaded.preferences.followAppDarkTheme)

            // Corrupted JSON falls back cleanly
            File(dir, "browser-store-v1.json").writeText("{corrupted")
            val recovered = store.load()
            assertTrue(recovered.bookmarks.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stripAmbientContextCleansLegacyHistoryMessages() {
        val clean = "深入精细化打磨完善\n第二行说明"
        assertEquals(clean, InAppBrowserPromptFormatter.stripAmbientContext(clean))

        val legacyBlock = """
            <in-app-browser-context source="ambient-ui-state">
            # In app browser:
            - Current URL: https://www.google.com/
            </in-app-browser-context>
        """.trimIndent()
        assertTrue(isSyntheticNonUserTimelineMessage(legacyBlock))
        assertEquals("", InAppBrowserPromptFormatter.stripAmbientContext(legacyBlock))
        assertEquals(clean, InAppBrowserPromptFormatter.stripAmbientContext("$clean\n\n$legacyBlock"))
        assertEquals(clean, InAppBrowserPromptFormatter.stripAmbientContext("$clean\n\n$legacyBlock\n\n$legacyBlock"))

        val truncatedPreview = "深入精细化打磨完善\n\n<in-app-browser-context source=\"ambient-ui-state\">\nThis block is automa"
        assertEquals("深入精细化打磨完善", InAppBrowserPromptFormatter.stripAmbientContext(truncatedPreview))
    }

    @Test
    fun viewportPresetsResolveEffectiveDimensions() {
        val mobile = BrowserViewportConfig(preset = BrowserViewportPreset.MOBILE)
        assertEquals(390, mobile.effectiveWidthPx)
        assertEquals(844, mobile.effectiveHeightPx)
        val adaptive = BrowserViewportConfig(preset = BrowserViewportPreset.ADAPTIVE)
        assertNull(adaptive.effectiveWidthPx)
        val custom = BrowserViewportConfig(preset = BrowserViewportPreset.CUSTOM, customWidthPx = 1024, customHeightPx = 768)
        assertEquals(1024, custom.effectiveWidthPx)
        assertEquals(768, custom.effectiveHeightPx)
    }
}
