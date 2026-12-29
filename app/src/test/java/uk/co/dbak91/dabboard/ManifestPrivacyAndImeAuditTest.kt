package uk.co.dbak91.dabboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ManifestPrivacyAndImeAuditTest {

    @Test
    fun `audit AndroidManifest enforces zero INTERNET permission and disables cloud backup`() {
        val manifestFile = File("src/main/AndroidManifest.xml")
        assertTrue("AndroidManifest.xml must exist", manifestFile.exists())
        val xml = manifestFile.readText(Charsets.UTF_8)

        // Forbidden privacy-invasive permissions
        val forbidden = listOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "android.permission.READ_CONTACTS",
            "android.permission.RECORD_AUDIO"
        )
        for (perm in forbidden) {
            assertFalse("Privacy violation: $perm must NEVER appear in AndroidManifest.xml!", xml.contains(perm))
        }

        // Cloud backup must be disabled so personal typing profiles never leave device silently
        assertTrue("allowBackup=\"false\" must be declared", xml.contains("android:allowBackup=\"false\""))
        assertTrue("fullBackupContent=\"false\" must be declared", xml.contains("android:fullBackupContent=\"false\""))

        // Proper native Android IME service declaration
        assertTrue("DabBoardService must require BIND_INPUT_METHOD", xml.contains("android.permission.BIND_INPUT_METHOD"))
        assertTrue("DabBoardService must declare InputMethod action", xml.contains("android.view.InputMethod"))
        assertTrue("DabBoardService must reference @xml/method", xml.contains("@xml/method"))
    }

    @Test
    fun `audit IME subtype defaults to British English en_GB`() {
        val methodFile = File("src/main/res/xml/method.xml")
        assertTrue("res/xml/method.xml must exist", methodFile.exists())
        val xml = methodFile.readText(Charsets.UTF_8)
        assertTrue("Default IME subtype locale must be en_GB", xml.contains("android:imeSubtypeLocale=\"en_GB\""))
    }
}
