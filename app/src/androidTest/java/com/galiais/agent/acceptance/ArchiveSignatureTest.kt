package com.galiais.agent.acceptance

import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.junit.Test

/** Parse the supplied archive through Android itself without installing it over the host. */
class ArchiveSignatureTest {
    @Suppress("DEPRECATION")
    @Test fun panelServiceRequiresSignatureAndRejectsHostAsPanel() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val wire = com.galiais.bridge.PanelProtocol
        val pm = app.packageManager
        val component = android.content.ComponentName(app.packageName, wire.SERVICE)
        val service = pm.getServiceInfo(component, 0)
        val permission = app.packageName + ".permission.SESSION_PANEL"
        check(service.enabled && service.exported && service.permission == permission)
        check(service.processName == app.applicationInfo.processName)
        val info = pm.getPermissionInfo(permission, 0)
        check(info.packageName == app.packageName && info.protection == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE)
        val panel = wire.panelPackage(app.packageName)
        check(!wire.trusted(pm, app.packageName, panel, app.applicationInfo.uid))
        check(!wire.trusted(pm, app.packageName, panel, android.os.Process.SYSTEM_UID))
    }

    @Suppress("DEPRECATION")
    @Test fun androidRecognizesSingleSigner() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val args = InstrumentationRegistry.getArguments()
        val release = args.getString("checkRelease") == "true"
        val file = if (release) File(app.filesDir, "candidate.apk") else File(app.applicationInfo.sourceDir)
        check(file.isFile && file.length() > 0)
        val info = checkNotNull(app.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)) {
            "Android could not parse the APK"
        }
        check(info.packageName == if (release) "com.galiais.agent" else app.packageName)
        val signer = checkNotNull(info.signingInfo).apkContentsSigners.single()
        val digest = MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
            .joinToString("") { "%02x".format(it) }
        if (release) {
            val expected = checkNotNull(args.getString("expectedSignerSha256"))
            check(digest == expected) { "Unexpected signing certificate" }
        }
        ZipFile(file).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.filter { it.startsWith("META-INF/") }.toSet()
            check("META-INF/MANIFEST.MF" in names) { "Missing JAR manifest" }
            check(names.any { it.endsWith(".SF") && listOf(".RSA", ".DSA", ".EC").any { ext ->
                it.removeSuffix(".SF") + ext in names
            } }) { "Missing JAR signer" }
        }
    }
}
