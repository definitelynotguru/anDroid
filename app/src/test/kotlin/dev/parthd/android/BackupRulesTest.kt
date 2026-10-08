package dev.parthd.android

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

// Sign-in credentials are kept in app storage, so no backup or device transfer may copy app data.
class BackupRulesTest {
    private val android = "http://schemas.android.com/apk/res/android"

    private fun parse(file: File): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

    private fun manifest(): Element {
        val path = System.getProperty("app.manifest") ?: throw AssertionError("app.manifest system property is not set")
        return parse(File(path)).getElementsByTagName("application").item(0) as Element
    }

    @Test
    fun manifestTurnsBackupOffAndPointsAtTheExtractionRules() {
        val application = manifest()
        assertEquals("false", application.getAttributeNS(android, "allowBackup"))
        assertEquals("false", application.getAttributeNS(android, "fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", application.getAttributeNS(android, "dataExtractionRules"))
    }

    @Test
    fun extractionRulesExcludeEveryDomainFromCloudBackupAndDeviceTransfer() {
        val url = javaClass.getResource("/xml/data_extraction_rules.xml") ?: throw AssertionError("Missing xml/data_extraction_rules.xml")
        val rules = parse(File(url.toURI())).documentElement
        fun excluded(section: String): Set<String> {
            val element = rules.getElementsByTagName(section).item(0) as? Element ?: return emptySet()
            val excludes = element.getElementsByTagName("exclude")
            return (0 until excludes.length).map { (excludes.item(it) as Element).getAttribute("domain") }.toSet()
        }
        val all = setOf("root", "file", "database", "sharedpref", "external")
        assertEquals(all, excluded("cloud-backup"))
        assertEquals(all, excluded("device-transfer"))
    }
}
