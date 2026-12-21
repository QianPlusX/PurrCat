package com.galiais.agent

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import com.galiais.agent.island.DynamicIslandDesign
import com.galiais.agent.island.IslandPhase
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.YarnCatalogIcon
import java.io.File
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class YarnGlyphTest {
    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private val drawable = main.resolve("res/drawable")
    private val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    private val resources = R.drawable::class.java.declaredFields
        .filter { it.name.startsWith("sol_yarn_") }.associate { it.getInt(null) to it.name }

    @Test fun everyBuiltInVectorHasItsOwnDrawingAndRetainsDirection() {
        val originals = GaliaisIcons::class.java.declaredMethods
            .filter { it.returnType == ImageVector::class.java && it.parameterCount == 0 && it.name.startsWith("get") }
            .map { it.invoke(GaliaisIcons) as ImageVector }
        assertTrue(originals.isNotEmpty())
        assertEquals(originals.map { it.name }.sorted(), YarnCatalogIcon.entries.map { it.name }.sorted())
        val paths = mutableSetOf<List<String>>()
        for (source in originals) {
            val glyph = YarnCatalogIcon.valueOf(source.name)
            assertSame(source, glyph.original())
            assertTrue(glyph.label.isNotBlank() && glyph.section.isNotBlank())
            val file = drawable.resolve(resources.getValue(requireNotNull(GaliaisIcons.yarnResource(source))) + ".xml")
            val root = xml.parse(file).documentElement
            assertEquals(source.name, 608f, source.viewportWidth)
            assertEquals(source.name, 608f, source.viewportHeight)
            assertEquals(source.name, source.autoMirror, root.getAttribute("android:autoMirrored").toBoolean())
            assertEquals("24", root.getAttribute("android:viewportWidth"))
            assertEquals("24", root.getAttribute("android:viewportHeight"))
            assertTrue(source.name, paths.add(pathData(root)))
        }
    }

    @Test fun launcherAndRoundIconResolveYarnArtworkWithoutAPinnedShortcut() {
        val app = xml.parse(main.resolve("AndroidManifest.xml")).getElementsByTagName("application").item(0) as Element
        for (attribute in listOf("icon", "roundIcon")) {
            val ref = app.getAttribute("android:$attribute")
            assertTrue(ref.startsWith("@mipmap/"))
            val icon = xml.parse(main.resolve("res/mipmap-anydpi-v26/${ref.substringAfter('/')}.xml")).documentElement
            assertEquals("adaptive-icon", icon.tagName)
            fun layer(name: String) = (icon.getElementsByTagName(name).item(0) as Element).getAttribute("android:drawable")
            assertEquals("@drawable/sol_yarn_launcher", layer("foreground"))
            assertEquals("@drawable/sol_yarn_launcher_mono", layer("monochrome"))
            assertTrue(drawable.resolve(layer("background").substringAfter('/') + ".xml").isFile)
        }
        for (name in listOf("sol_yarn_launcher", "sol_yarn_launcher_mono")) {
            val vector = xml.parse(drawable.resolve("$name.xml")).documentElement
            assertEquals("108", vector.getAttribute("android:viewportWidth"))
            assertEquals("108", vector.getAttribute("android:viewportHeight"))
        }
    }

    @Test fun legacyLauncherBitmapsShareTheSameArtworkAtAllDensities() {
        for ((density, size) in mapOf("mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192)) {
            val dir = main.resolve("res/mipmap-$density")
            val square = ImageIO.read(dir.resolve("ic_launcher.png"))
            val round = ImageIO.read(dir.resolve("ic_launcher_round.png"))
            for (image in listOf(square, round)) {
                assertEquals(size, image.width)
                assertEquals(size, image.height)
            }
            assertEquals(255, square.getRGB(0, 0) ushr 24)
            assertEquals(0, round.getRGB(0, 0) ushr 24)
            for (y in 0 until size) for (x in 0 until size) {
                if (kotlin.math.hypot(x + 0.5 - size / 2, y + 0.5 - size / 2) < size / 2 - 1) {
                    assertEquals(density, square.getRGB(x, y), round.getRGB(x, y))
                }
            }
        }
    }

    @Test fun unrelatedVectorsWithTheSameNameStayUntouched() {
        val foreign = ImageVector.Builder("Check", 24.dp, 24.dp, 24f, 24f).build()
        assertNotNull(GaliaisIcons.yarnResource(GaliaisIcons.Check))
        assertNull(GaliaisIcons.yarnResource(foreign))
    }

    @Test fun everyArtworkPathParsesAndUsesRoundInkStrokes() {
        val files = drawable.listFiles()!!.filter { it.name.startsWith("sol_yarn_") }
        assertTrue(files.isNotEmpty())
        for (file in files) {
            val root = xml.parse(file).documentElement
            assertEquals(file.name, "vector", root.tagName)
            val data = pathData(root)
            assertTrue(file.name, data.isNotEmpty())
            for (d in data) assertTrue(file.name, addPathNodes(d).isNotEmpty())
        }
    }

    @Test fun badgesAreDistinctAndUnknownEnginesKeepTheirInitials() {
        val ids = listOf("codex", "claude", "antigravity", "pi", "omp", "gemini", "opencode", "qwen", "goose", "aider")
        val badges = ids.map { requireNotNull(yarnBadge(it)) }
        assertEquals(ids.size, badges.distinct().size)
        ids.zip(badges).forEach { (id, resource) ->
            assertEquals("sol_yarn_agent_$id", resources.getValue(resource))
        }
        assertNull(yarnBadge("plugin"))
        assertNull(yarnBadge(null))
    }

    @Test fun islandArtworkPreservesMeasuredProgressAndDistinguishesDecisions() {
        for (progress in listOf(0, 25, 100)) {
            assertEquals(0, DynamicIslandDesign.yarnGlyph(IslandPhase.TOOL_RUNNING, progress))
        }
        val phases = listOf(IslandPhase.THINKING, IslandPhase.APPROVAL, IslandPhase.QUESTION,
            IslandPhase.COMPLETED, IslandPhase.FAILED)
        val icons = phases.map { DynamicIslandDesign.yarnGlyph(it, null) }
        assertEquals(phases.size, icons.distinct().size)
        assertTrue(icons.all { it in resources })
    }

    @Test fun appIconsUseTheThemeAwareRenderingPath() {
        val source = main.resolve("java/com/galiais/agent")
        val bypass = Regex("""\bIcon\s*\(|rememberVectorPainter\(GaliaisIcons\.""")
        val missed = source.walkTopDown().filter { it.extension == "kt" && it.name != "SolIcon.kt" }
            .filter { bypass.containsMatchIn(it.readText()) }.toList()
        assertTrue(missed.toString(), missed.isEmpty())
    }

    private fun pathData(root: Element): List<String> {
        val nodes = root.getElementsByTagName("path")
        return List(nodes.length) { index ->
            val path = nodes.item(index) as Element
            if (path.hasAttribute("android:strokeColor")) {
                assertEquals("round", path.getAttribute("android:strokeLineCap"))
                assertEquals("round", path.getAttribute("android:strokeLineJoin"))
                assertTrue(path.getAttribute("android:strokeWidth").toFloat() > 0f)
            }
            path.getAttribute("android:pathData").trim()
        }
    }
}
