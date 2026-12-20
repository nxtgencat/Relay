package app.relay.sms

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.connection.service.GatewayService
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element

/**
 * M4 Task 3 manifest freeze: GatewayService is `foregroundServiceType=
 * "specialUse"` with the PROPERTY_SPECIAL_USE_FGS_SUBTYPE property, and the
 * FGS permissions are declared. Primary path: PackageManager service info;
 * fallback (if Robolectric does not surface the type): parsed app manifest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GatewayManifestTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun gatewayService_isSpecialUseWithSubtypeAndPermissions() {
        val pm = context.packageManager
        val component = ComponentName(context, GatewayService::class.java)
        val viaPackageManager = try {
            val info = pm.getServiceInfo(component, PackageManager.GET_META_DATA)
            // ServiceInfo.foregroundServiceType (API 29) == FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            // (API 34, 1 shl 30) — read reflectively so this test needs no
            // @RequiresApi (lint's UseSdkSuppress) while still exercising PM.
            val fgsType = info.javaClass.getField("foregroundServiceType").getInt(info)
            fgsType == FOREGROUND_SERVICE_TYPE_SPECIAL_USE &&
                info.metaData?.getString(SUBTYPE_KEY) == SUBTYPE_VALUE &&
                hasPermission(pm, "android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
        } catch (e: Exception) {
            false
        }
        if (!viaPackageManager) {
            assertManifestXml()
        }
    }

    private fun hasPermission(pm: PackageManager, permission: String): Boolean {
        val pkg = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        return pkg.requestedPermissions?.contains(permission) == true
    }

    private fun assertManifestXml() {
        val file = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
        assertTrue("app AndroidManifest.xml not found from ${File(".").absolutePath}", file != null)

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val services = doc.getElementsByTagName("service")
        var service: Element? = null
        for (i in 0 until services.length) {
            val element = services.item(i) as Element
            if (element.getAttribute("android:name") == GatewayService::class.java.name) {
                service = element
            }
        }
        assertTrue("GatewayService not declared in app manifest", service != null)
        assertEquals("specialUse", service!!.getAttribute("android:foregroundServiceType"))
        assertEquals("false", service.getAttribute("android:exported"))

        var subtypeFound = false
        val properties = service.getElementsByTagName("property")
        for (i in 0 until properties.length) {
            val property = properties.item(i) as Element
            if (property.getAttribute("android:name") == SUBTYPE_KEY &&
                property.getAttribute("android:value") == SUBTYPE_VALUE
            ) {
                subtypeFound = true
            }
        }
        assertTrue("PROPERTY_SPECIAL_USE_FGS_SUBTYPE property missing/incorrect", subtypeFound)

        val permissions = mutableSetOf<String>()
        val usesPermissions = doc.getElementsByTagName("uses-permission")
        for (i in 0 until usesPermissions.length) {
            permissions.add((usesPermissions.item(i) as Element).getAttribute("android:name"))
        }
        assertTrue(
            "FOREGROUND_SERVICE_SPECIAL_USE permission missing",
            permissions.contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE"),
        )
        assertTrue(
            "FOREGROUND_SERVICE permission missing",
            permissions.contains("android.permission.FOREGROUND_SERVICE"),
        )
    }

    private companion object {
        const val SUBTYPE_KEY = "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
        const val SUBTYPE_VALUE = "sms gateway persistent server connection"

        /** `ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE` (API 34) value. */
        const val FOREGROUND_SERVICE_TYPE_SPECIAL_USE: Int = 1 shl 30
    }
}
