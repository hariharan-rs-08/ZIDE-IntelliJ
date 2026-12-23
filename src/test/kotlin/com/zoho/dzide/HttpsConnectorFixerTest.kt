package com.zoho.dzide

import com.zoho.dzide.config.replacer.InstallXmlParser
import com.zoho.dzide.config.replacer.XmlDom
import com.zoho.dzide.config.replacer.XmlReplacer
import com.zoho.dzide.zide.DeploymentConfigPatcher
import com.zoho.dzide.zide.HttpsConnectorFixer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files

class HttpsConnectorFixerTest {

    private val pass = "t3st-Pa55"
    private lateinit var dir: File

    @Before fun setUp() { dir = Files.createTempDirectory("https-fixer").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private val httpConnector =
        """<Connector port="8080" redirectPort="8443" compression="on" compressionMinSize="1024" debug="4" maxSpareThreads="75" connectionTimeout="20000"/>"""

    private fun serverXml(vararg connectors: String) = """
        <?xml version="1.0" encoding="UTF-8"?>
        <Server port="9285">
            <Service name="Catalina">
                $httpConnector
                <!-- <Connector port="8443" SSLEnabled="true" keystoreFile="conf/old.keystore"/> -->
                ${connectors.joinToString("\n                ")}
                <Engine name="Catalina" defaultHost="localhost">
                    <Host name="localhost" appBase="webapps"/>
                </Engine>
            </Service>
        </Server>
    """.trimIndent() + "\n"

    private val legacy =
        """<Connector SSLEnabled="true" acceptCount="100" clientAuth="false" debug="4" keystoreFile="conf/sas.keystore" keystorePass="$pass" keystoreType="JKS" maxSpareThreads="75" port="8445" scheme="https" secure="true" sslProtocol="TLS"/>"""

    private fun nested(q: Char, port: String = "8443") = """<Connector port=${q}$port${q} scheme=${q}https${q} secure=${q}true${q} SSLEnabled=${q}true${q}>
                    <SSLHostConfig hostName=${q}_default_${q}>
                        <Certificate certificateKeystoreFile=${q}conf/sas.keystore${q} certificateKeystorePassword=${q}$pass${q} certificateKeystoreType=${q}JKS${q} type=${q}RSA${q}/>
                    </SSLHostConfig>
                </Connector>"""

    private fun file(content: String) = File(dir, "server.xml").apply { writeText(content) }

    private fun connectors(f: File): List<Element> {
        val nodes = XmlDom.newBuilder().parse(f).getElementsByTagName("Connector")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun sslConnectors(f: File) = connectors(f).filter { it.getAttribute("SSLEnabled") == "true" }

    private fun fix(f: File, port: String? = "8443", version: String? = "10.1.63.0") =
        HttpsConnectorFixer.fix(f, port, version)

    @Test
    fun sasTemplatePlainConnectorIsUntouched() {
        val content = serverXml("""<Connector port="8443" scheme="https" secure="true" connectionTimeout="20000"/>""")
        val f = file(content)
        val r = fix(f)
        assertFalse(r.changed)
        assertTrue(r.actions.isEmpty())
        assertEquals(content, f.readText())
    }

    @Test
    fun legacyConnectorIsConvertedWithItsOwnKeystore() {
        val f = file(serverXml(legacy))
        val r = fix(f)
        assertTrue(r.changed)
        val ssl = sslConnectors(f).single()
        assertEquals("8443", ssl.getAttribute("port"))
        for (gone in listOf("keystoreFile", "keystorePass", "keystoreType", "sslProtocol", "clientAuth", "debug", "maxSpareThreads")) {
            assertFalse(gone, ssl.hasAttribute(gone))
        }
        val hostConfig = ssl.getElementsByTagName("SSLHostConfig").let { assertEquals(1, it.length); it.item(0) as Element }
        assertEquals("_default_", hostConfig.getAttribute("hostName"))
        assertEquals("TLS", hostConfig.getAttribute("sslProtocol"))
        assertEquals("none", hostConfig.getAttribute("certificateVerification"))
        val cert = hostConfig.getElementsByTagName("Certificate").let { assertEquals(1, it.length); it.item(0) as Element }
        assertEquals("conf/sas.keystore", cert.getAttribute("certificateKeystoreFile"))
        assertEquals(pass, cert.getAttribute("certificateKeystorePassword"))
        assertEquals("JKS", cert.getAttribute("certificateKeystoreType"))
        assertEquals(setOf("conf/sas.keystore"), r.keystoreFiles)
    }

    @Test
    fun nestedConnectorInEitherQuoteStyleKeepsEverythingButThePort() {
        for (q in listOf('"', '\'')) {
            val f = file(serverXml(nested(q, port = "8443")))
            assertFalse("quote $q", fix(f).changed)
            val content = serverXml(nested(q, port = "9443"))
            val g = file(content)
            val r = fix(g)
            assertTrue(r.changed)
            val ssl = sslConnectors(g).single()
            assertEquals("8443", ssl.getAttribute("port"))
            assertEquals(pass, (ssl.getElementsByTagName("Certificate").item(0) as Element).getAttribute("certificateKeystorePassword"))
            assertEquals(1, ssl.getElementsByTagName("SSLHostConfig").length)
        }
    }

    @Test
    fun noHttpsConnectorMeansNoInsertion() {
        val content = serverXml()
        val f = file(content)
        assertFalse(fix(f).changed)
        assertEquals(content, f.readText())
        assertEquals(1, connectors(f).size)
    }

    @Test
    fun duplicatesOnOnePortKeepTheValidNestedOne() {
        val f = file(serverXml(legacy.replace("8445", "8443"), nested('"')))
        val r = fix(f)
        val ssl = sslConnectors(f).single()
        assertEquals(1, ssl.getElementsByTagName("SSLHostConfig").length)
        assertEquals("true", ssl.getAttribute("secure"))
        assertTrue(r.actions.any { it.contains("removed duplicate") })
        assertFalse(ssl.hasAttribute("keystoreFile"))
    }

    @Test
    fun secondRunIsByteIdentical() {
        val f = file(serverXml(legacy))
        fix(f)
        val once = f.readText()
        val r = fix(f)
        assertFalse(r.changed)
        assertEquals(once, f.readText())
    }

    @Test
    fun oldTomcatKeepsLegacyAttributes() {
        val f = file(serverXml(legacy))
        fix(f, version = "8.0.53.0")
        val ssl = sslConnectors(f).single()
        assertEquals("conf/sas.keystore", ssl.getAttribute("keystoreFile"))
        assertEquals(0, ssl.getElementsByTagName("SSLHostConfig").length)
        assertEquals("8443", ssl.getAttribute("port"))
    }

    @Test
    fun httpConnectorAndCommentsAreUntouched() {
        val f = file(serverXml(legacy))
        fix(f)
        val out = f.readText()
        assertTrue(out.contains("<!-- <Connector port=\"8443\" SSLEnabled=\"true\" keystoreFile=\"conf/old.keystore\"/> -->"))
        val http = connectors(f).first()
        assertEquals("8080", http.getAttribute("port"))
        assertEquals("8443", http.getAttribute("redirectPort"))
        assertEquals("on", http.getAttribute("compression"))
        assertEquals("4", http.getAttribute("debug"))
        assertEquals("75", http.getAttribute("maxSpareThreads"))
        assertTrue(XmlDom.newBuilder().parse(f).documentElement.tagName == "Server")
    }

    @Test
    fun sslWithoutCertificateWarnsAndKeepsTheFile() {
        val content = serverXml("""<Connector port="8443" SSLEnabled="true" scheme="https"/>""")
        val f = file(content)
        val r = fix(f)
        assertFalse(r.changed)
        assertEquals(content, f.readText())
        assertTrue(r.actions.single().startsWith("WARNING:"))
    }

    @Test
    fun portTakenByAnotherConnectorIsNotReused() {
        val f = file(serverXml("""<Connector port="8443" scheme="https" secure="true"/>""", legacy))
        val r = fix(f)
        assertEquals("8445", sslConnectors(f).single().getAttribute("port"))
        assertTrue(r.actions.any { it.startsWith("WARNING:") && it.contains("already used") })
    }

    @Test
    fun actionsNeverContainThePassword() {
        val f = file(serverXml(legacy, nested('\'', "8443")))
        val r = fix(f)
        assertTrue(r.actions.isNotEmpty())
        r.actions.forEach { assertFalse(it, it.contains(pass)) }
    }

    @Test
    fun legacyVersionDetection() {
        assertTrue(DeploymentConfigPatcher.usesLegacySslAttributes("7.0.109.0"))
        assertTrue(DeploymentConfigPatcher.usesLegacySslAttributes("8.0.53.0"))
        assertFalse(DeploymentConfigPatcher.usesLegacySslAttributes("8.5.100.0"))
        assertFalse(DeploymentConfigPatcher.usesLegacySslAttributes("10.1.63.0"))
        assertFalse(DeploymentConfigPatcher.usesLegacySslAttributes(null))
    }

    @Test
    fun patcherUsesTomcatVersionFromServiceXmlAndFixesBothFiles() {
        val tomcat = File(dir, "tomcat").apply { File(this, "conf").mkdirs() }
        File(tomcat, "conf/server.xml.orig").writeText(serverXml(legacy))
        File(tomcat, "conf/server.xml").writeText(serverXml(legacy))
        val ctx = DeploymentConfigPatcher.buildPatchContext(
            mapOf("ZIDE.DEPLOYMENT_FOLDER" to dir.path, "ZIDE.PARENT_SERVICE" to "svc", "ZIDE.TOMCAT_VERSION" to "10.1.63.0"),
            mapOf("ZIDE.HTTPS_PORT" to "8443"),
            tomcat.path
        )!!
        assertEquals("10.1.63.0", ctx.tomcatVersion)
        val fix = DeploymentConfigPatcher.fixHttpsConnectors(ctx)
        assertTrue(fix.keystoreMissing)   // conf/sas.keystore absent in the temp Tomcat
        for (name in listOf("server.xml.orig", "server.xml")) {
            assertEquals(name, 1, sslConnectors(File(tomcat, "conf/$name")).single().getElementsByTagName("Certificate").length)
        }
        File(tomcat, "conf/sas.keystore").writeText("x")
        assertFalse(DeploymentConfigPatcher.fixHttpsConnectors(ctx).keystoreMissing)
    }

    // ---- install.xml path ------------------------------------------------------------------

    @Test
    fun lineSeparatorPlaceholderLetsNestedInstallXmlEntryReplaceWholeConnector() {
        // Same shape as zharehub_cloud / MyZohoPhotoZServer install.xml (password is a test value).
        val installXml = File(dir, "install.xml").apply {
            writeText(
                """
                <?xml version="1.0" ?>
                <configurations>
                  <configuration branch="default">
                    <files>
                      <file path="conf/server.xml.orig" type="xml">
                        <property xpath="//Connector[@scheme='https']" regex="(?s:.+)">
                          <value><![CDATA[<Connector port="{ZIDE.HTTPS_PORT}" scheme="https" secure="true" SSLEnabled="true">{ZIDE.LINE_SEPARATOR}<SSLHostConfig hostName="_default_">{ZIDE.LINE_SEPARATOR}<Certificate certificateKeystoreFile="conf/sas.keystore" certificateKeystorePassword="$pass" certificateKeystoreType="JKS" type="RSA"/>{ZIDE.LINE_SEPARATOR}</SSLHostConfig>{ZIDE.LINE_SEPARATOR}</Connector>]]></value>
                        </property>
                      </file>
                    </files>
                  </configuration>
                </configurations>
                """.trimIndent()
            )
        }
        val rules = InstallXmlParser(installXml, mapOf("ZIDE.HTTPS_PORT" to "8443")).parse("default")
        val change = rules.getValue("conf/server.xml.orig:xml").single()
        assertFalse(change["replace"]!!.contains("{ZIDE."))
        assertTrue(change["replace"]!!.contains(System.lineSeparator() + "<SSLHostConfig"))

        // Applied twice: first on the legacy connector, then on its own (multi-line) output.
        val f = file(serverXml(legacy))
        XmlReplacer.replace(rules.getValue("conf/server.xml.orig:xml"), f)
        XmlReplacer.replace(rules.getValue("conf/server.xml.orig:xml"), f)
        val ssl = sslConnectors(f).single()
        assertEquals("8443", ssl.getAttribute("port"))
        assertEquals(1, ssl.getElementsByTagName("SSLHostConfig").length)
        assertEquals(1, ssl.getElementsByTagName("Certificate").length)
        assertFalse(ssl.hasAttribute("keystoreFile"))
        assertFalse(fix(f).changed)   // the fixer then sees a valid connector
    }
}
