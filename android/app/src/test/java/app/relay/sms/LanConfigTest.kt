package app.relay.sms

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M4 review wave (LAN cleartext): flavor-based networkSecurityConfig.
 * Approach: parse the actual source XML files the build merges
 * (`src/main`, `src/direct`, `src/fdroid` res dirs) and assert the
 * base-config `cleartextTrafficPermitted` value each flavor ships.
 * Robolectric unit tests run with the `:app` module dir as working dir,
 * mirroring GatewayManifestTest's file lookup. The old
 * `src/debug/res/xml` loopback override is gone: a build-type res would
 * shadow the flavor config in directDebug builds, and the direct
 * flavor's blanket `true` already covers the loopback e2e path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanConfigTest {

    private fun cleartextPermitted(relativePath: String): Boolean {
        val candidates = listOf(File(relativePath), File("app/$relativePath"))
        val file = candidates.firstOrNull { it.isFile }
        assertTrue("network security config not found: $relativePath", file != null)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val bases = doc.getElementsByTagName("base-config")
        assertEquals("exactly one base-config in $relativePath", 1, bases.length)
        return (bases.item(0) as org.w3c.dom.Element)
            .getAttribute("cleartextTrafficPermitted") == "true"
    }

    @Test
    fun mainConfig_cleartextFalse() {
        assertFalse(cleartextPermitted("src/main/res/xml/network_security_config.xml"))
    }

    @Test
    fun directFlavor_cleartextTrue() {
        assertTrue(cleartextPermitted("src/direct/res/xml/network_security_config.xml"))
    }

    @Test
    fun fdroidFlavor_cleartextFalse() {
        assertFalse(cleartextPermitted("src/fdroid/res/xml/network_security_config.xml"))
    }

    @Test
    fun debugBuildTypeOverride_removedSoFlavorConfigWins() {
        val inModule = File("src/debug/res/xml/network_security_config.xml")
        val fromRoot = File("app/src/debug/res/xml/network_security_config.xml")
        assertFalse("build-type override must not shadow flavor configs", inModule.isFile || fromRoot.isFile)
    }
}
