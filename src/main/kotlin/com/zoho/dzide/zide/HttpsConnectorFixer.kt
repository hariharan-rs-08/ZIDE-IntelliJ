package com.zoho.dzide.zide

import com.zoho.dzide.config.replacer.XmlDom
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File

/**
 * Brings the HTTPS connector(s) of a Tomcat `server.xml` (or `server.xml.orig`) into the form the
 * deployed Tomcat accepts. DOM based: whole `<Connector>` elements only, quote style and comments
 * don't matter.
 *
 * - Valid nested connector (`SSLHostConfig` with a certificate): kept; only `port` follows
 *   `ZIDE.HTTPS_PORT`.
 * - Tomcat 8.5-style connector (`keystoreFile`, `keystorePass`, `sslProtocol`, …) on Tomcat 8.5+:
 *   converted in place to `SSLHostConfig` + `Certificate`, using the connector's **own** keystore
 *   attributes (Tomcat 10.1 removed the connector-level ones, so the old form never opens the port).
 * - Several SSL connectors on one port: the first valid one stays, the rest are removed.
 * - Plain connectors (e.g. the SAS template's `scheme="https"` 8443 connector without
 *   `SSLEnabled`), HTTP and AJP connectors are never touched. No connector is ever added.
 *
 * The plugin holds no keystore password; action messages never contain attribute values.
 */
object HttpsConnectorFixer {

    data class FixResult(
        val changed: Boolean,
        /** Human-readable, secret-free. Prefixed with "WARNING:" when Tomcat will not open the port. */
        val actions: List<String>,
        /** Keystore files referenced by the remaining SSL connectors (as written, e.g. `conf/sas.keystore`). */
        val keystoreFiles: Set<String>
    )

    /** Connector-level SSL attributes removed in Tomcat 10.1 (moved to SSLHostConfig / Certificate). */
    private val LEGACY_SSL_ATTRS = listOf(
        "keystoreFile", "keystorePass", "keystoreType", "keystoreProvider", "keyAlias", "keyPass",
        "sslProtocol", "sslEnabledProtocols", "ciphers", "clientAuth",
        "truststoreFile", "truststorePass", "truststoreType", "truststoreProvider"
    )

    /** Ignored (and warned about) by modern Tomcat on any connector; removed from SSL connectors we rewrite. */
    private val OBSOLETE_ATTRS = listOf("debug", "maxSpareThreads")

    private enum class Kind { NESTED, LEGACY, NO_CERTIFICATE }

    private class SslConnector(val element: Element, var kind: Kind)

    fun fix(file: File, httpsPort: String?, tomcatVersion: String?): FixResult {
        if (!file.isFile) return FixResult(false, emptyList(), emptySet())
        val document = XmlDom.newBuilder().parse(file)
        val result = fix(document, httpsPort, tomcatVersion, file.name)
        if (result.changed) XmlDom.writeDocument(document, file)
        return result
    }

    internal fun fix(document: Document, httpsPort: String?, tomcatVersion: String?, label: String): FixResult {
        val port = httpsPort?.trim()?.takeIf { it.isNotEmpty() }
        val legacyTomcat = DeploymentConfigPatcher.usesLegacySslAttributes(tomcatVersion)
        val actions = mutableListOf<String>()
        var changed = false

        val connectors = document.getElementsByTagName("Connector").let { list -> (0 until list.length).map { list.item(it) as Element } }
        val ssl = connectors.mapNotNull { classify(it)?.let { kind -> SslConnector(it, kind) } }
        if (ssl.isEmpty()) return FixResult(false, emptyList(), emptySet())

        // 1. Convert legacy attribute connectors (Tomcat 8.5+ only); tidy nested ones.
        val converted = mutableSetOf<Element>()
        val touched = mutableSetOf<Element>()
        for (c in ssl) {
            when (c.kind) {
                Kind.LEGACY -> if (!legacyTomcat) {
                    convertToNested(c.element)
                    c.kind = Kind.NESTED
                    converted += c.element
                    touched += c.element
                    changed = true
                    actions += "$label: converted HTTPS connector on ${portOf(c.element)} to SSLHostConfig + Certificate"
                }
                Kind.NESTED -> if (!legacyTomcat && removeAttrs(c.element, LEGACY_SSL_ATTRS + OBSOLETE_ATTRS)) {
                    touched += c.element
                    changed = true
                    actions += "$label: removed obsolete connector-level SSL attributes from HTTPS connector on ${portOf(c.element)}"
                }
                Kind.NO_CERTIFICATE -> Unit
            }
        }

        // 2. One SSL connector per port: prefer one that was already valid, else the first.
        val kept = mutableListOf<SslConnector>()
        for ((p, group) in ssl.groupBy { portOf(it.element) }) {
            val keep = group.firstOrNull { it.kind == Kind.NESTED && it.element !in converted }
                ?: group.firstOrNull { it.kind == Kind.NESTED }
                ?: group.first()
            kept += keep
            for (dup in group) {
                if (dup === keep) continue
                removeElement(dup.element)
                changed = true
                actions += "$label: removed duplicate HTTPS connector on $p"
            }
        }

        // 3. Port follows ZIDE.HTTPS_PORT when there is a single SSL connector and the port is free.
        val single = kept.singleOrNull()
        if (port != null && single != null && portOf(single.element) != port) {
            val taken = connectors.any { it !== single.element && it.parentNode != null && portOf(it) == port }
            if (taken) {
                actions += "WARNING: $label: HTTPS port $port is already used by another connector; kept HTTPS connector on ${portOf(single.element)}"
            } else {
                val old = portOf(single.element)
                single.element.setAttribute(attrName(single.element, "port") ?: "port", port)
                touched += single.element
                changed = true
                actions += "$label: HTTPS connector port $old → $port"
            }
        }

        for (c in kept) {
            when {
                c.kind == Kind.NO_CERTIFICATE ->
                    actions += "WARNING: $label: HTTPS connector on ${portOf(c.element)} has no certificate; Tomcat will not start it"
                c.kind == Kind.LEGACY && legacyTomcat -> Unit // Tomcat 7 / 8.0: the attribute form is correct
                c.kind == Kind.NESTED && c.element !in touched ->
                    actions += "$label: HTTPS connector on ${portOf(c.element)} already valid (SSLHostConfig)"
            }
        }

        val keystores = kept.flatMap { keystoreFilesOf(it.element) }.toSet()
        return FixResult(changed, actions, keystores)
    }

    // ---- classification -------------------------------------------------------------------

    private fun classify(connector: Element): Kind? {
        val sslEnabled = attr(connector, "SSLEnabled").equals("true", ignoreCase = true)
        val hostConfigs = childElements(connector, "SSLHostConfig")
        val hasNestedCert = hostConfigs.any { hc ->
            childElements(hc, "Certificate").isNotEmpty() ||
                attr(hc, "certificateKeystoreFile").isNotEmpty() || attr(hc, "certificateFile").isNotEmpty()
        }
        val hasLegacyCert = attr(connector, "keystoreFile").isNotEmpty() ||
            attr(connector, "certificateKeystoreFile").isNotEmpty()
        return when {
            hasNestedCert -> Kind.NESTED
            hasLegacyCert && hostConfigs.isEmpty() -> Kind.LEGACY
            sslEnabled -> Kind.NO_CERTIFICATE
            else -> null // plain connector (http, ajp, or scheme="https" behind a proxy)
        }
    }

    // ---- conversion -----------------------------------------------------------------------

    private fun convertToNested(connector: Element) {
        val doc = connector.ownerDocument
        val take = { name: String -> attr(connector, name).also { removeAttrs(connector, listOf(name)) } }

        val hostConfig = doc.createElement("SSLHostConfig").apply { setAttribute("hostName", "_default_") }
        take("sslProtocol").takeIf { it.isNotEmpty() }?.let { hostConfig.setAttribute("sslProtocol", it) }
        take("sslEnabledProtocols").takeIf { it.isNotEmpty() }?.let { hostConfig.setAttribute("protocols", it) }
        take("ciphers").takeIf { it.isNotEmpty() }?.let { hostConfig.setAttribute("ciphers", it) }
        take("clientAuth").takeIf { it.isNotEmpty() }?.let { hostConfig.setAttribute("certificateVerification", verificationFor(it)) }
        for (name in listOf("truststoreFile", "truststorePass", "truststoreType", "truststoreProvider")) {
            take(name).takeIf { it.isNotEmpty() }?.let { hostConfig.setAttribute(name, it) }
        }

        val certificate = doc.createElement("Certificate")
        // Tomcat 8.5/9 also accepted certificate* attributes on the connector itself.
        val keystoreFile = take("keystoreFile").ifEmpty { take("certificateKeystoreFile") }
        val keystorePass = take("keystorePass").ifEmpty { take("certificateKeystorePassword") }
        val keystoreType = take("keystoreType").ifEmpty { take("certificateKeystoreType") }
        certificate.setAttribute("certificateKeystoreFile", keystoreFile)
        if (keystorePass.isNotEmpty()) certificate.setAttribute("certificateKeystorePassword", keystorePass)
        certificate.setAttribute("certificateKeystoreType", keystoreType.ifEmpty { "JKS" })
        take("keystoreProvider").takeIf { it.isNotEmpty() }?.let { certificate.setAttribute("certificateKeystoreProvider", it) }
        take("keyAlias").takeIf { it.isNotEmpty() }?.let { certificate.setAttribute("certificateKeyAlias", it) }
        take("keyPass").takeIf { it.isNotEmpty() }?.let { certificate.setAttribute("certificateKeyPassword", it) }
        certificate.setAttribute("type", "RSA")

        removeAttrs(connector, OBSOLETE_ATTRS)
        if (attr(connector, "SSLEnabled").isEmpty()) connector.setAttribute("SSLEnabled", "true")
        if (attr(connector, "scheme").isEmpty()) connector.setAttribute("scheme", "https")
        if (attr(connector, "secure").isEmpty()) connector.setAttribute("secure", "true")

        // Indent children one level deeper than the connector itself.
        val indent = indentOf(connector)
        val step = "    "
        while (connector.firstChild != null) connector.removeChild(connector.firstChild)
        hostConfig.appendChild(doc.createTextNode("\n$indent$step$step"))
        hostConfig.appendChild(certificate)
        hostConfig.appendChild(doc.createTextNode("\n$indent$step"))
        connector.appendChild(doc.createTextNode("\n$indent$step"))
        connector.appendChild(hostConfig)
        connector.appendChild(doc.createTextNode("\n$indent"))
    }

    private fun verificationFor(clientAuth: String): String = when (clientAuth.trim().lowercase()) {
        "true", "yes", "require", "required" -> "required"
        "want", "optional" -> "optional"
        else -> "none"
    }

    // ---- DOM helpers ----------------------------------------------------------------------

    /** Attribute value, name matched case-insensitively; "" when absent. */
    private fun attr(element: Element, name: String): String =
        attrName(element, name)?.let { element.getAttribute(it) }.orEmpty()

    private fun attrName(element: Element, name: String): String? {
        val attrs = element.attributes
        return (0 until attrs.length).map { attrs.item(it).nodeName }.firstOrNull { it.equals(name, ignoreCase = true) }
    }

    private fun removeAttrs(element: Element, names: List<String>): Boolean {
        var removed = false
        for (name in names) {
            val actual = attrName(element, name) ?: continue
            element.removeAttribute(actual)
            removed = true
        }
        return removed
    }

    private fun portOf(connector: Element): String = attr(connector, "port").ifEmpty { "?" }

    private fun childElements(parent: Element, name: String): List<Element> {
        val children = parent.childNodes
        return (0 until children.length).map { children.item(it) }
            .filterIsInstance<Element>().filter { it.tagName == name }
    }

    private fun keystoreFilesOf(connector: Element): List<String> {
        val nested = childElements(connector, "SSLHostConfig").flatMap { hc ->
            childElements(hc, "Certificate").map { attr(it, "certificateKeystoreFile") } + attr(hc, "certificateKeystoreFile")
        }
        return (nested + attr(connector, "keystoreFile")).filter { it.isNotEmpty() }
    }

    /** Whitespace after the last newline of the text node before [element] ("" when none). */
    private fun indentOf(element: Element): String {
        val prev = element.previousSibling
        if (prev == null || prev.nodeType != Node.TEXT_NODE) return ""
        val text = prev.nodeValue
        val tail = text.substringAfterLast('\n', missingDelimiterValue = "")
        return if (tail.isBlank()) tail else ""
    }

    /** Removes the element and the indentation before it, so no blank line is left behind. */
    private fun removeElement(element: Element) {
        val parent = element.parentNode ?: return
        val prev = element.previousSibling
        if (prev != null && prev.nodeType == Node.TEXT_NODE && prev.nodeValue.isBlank()) {
            // Drop the element's own line break + indentation; the text after it starts the next line.
            val text = prev.nodeValue
            val lastNl = text.lastIndexOf('\n')
            if (lastNl >= 0) prev.nodeValue = text.substring(0, lastNl)
        }
        parent.removeChild(element)
    }
}
