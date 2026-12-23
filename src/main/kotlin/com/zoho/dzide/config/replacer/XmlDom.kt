package com.zoho.dzide.config.replacer

import org.w3c.dom.Document
import org.w3c.dom.Node
import java.io.File
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** Shared DOM read/write for deployment XML (server.xml, server.xml.orig, …). */
internal object XmlDom {

    /** Non-validating, no external DTD/entities; DOCTYPE allowed (Tomcat/SAS files may carry one). */
    fun newBuilder(): DocumentBuilder = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isNamespaceAware = false
    }.newDocumentBuilder()

    fun nodeToString(node: Node): String {
        val writer = StringWriter()
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        }.transform(DOMSource(node), StreamResult(writer))
        return writer.toString()
    }

    /**
     * Writes without re-indenting: existing whitespace is kept as-is, so repeated runs are
     * byte-stable (indenting on top of existing whitespace adds blank lines every run).
     */
    fun writeDocument(document: Document, file: File) {
        document.xmlStandalone = true
        val transformer = TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
            setOutputProperty(OutputKeys.METHOD, "xml")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            document.doctype?.let { doctype ->
                doctype.publicId?.let { setOutputProperty(OutputKeys.DOCTYPE_PUBLIC, it) }
                doctype.systemId?.let { setOutputProperty(OutputKeys.DOCTYPE_SYSTEM, it) }
            }
        }
        val writer = StringWriter()
        transformer.transform(DOMSource(document), StreamResult(writer))
        file.writeText(tidy(writer.toString()))
    }

    /**
     * The JDK serializer puts the XML declaration and the first node on one line and drops the final
     * newline. Neither is a DOM node, so restoring both keeps repeated writes byte-stable.
     */
    internal fun tidy(xml: String): String {
        var out = xml
        if (out.startsWith("<?xml")) {
            val end = out.indexOf("?>")
            if (end > 0 && end + 2 < out.length && out[end + 2] != '\n' && out[end + 2] != '\r') {
                out = out.substring(0, end + 2) + "\n" + out.substring(end + 2)
            }
        }
        return if (out.endsWith("\n")) out else out + "\n"
    }
}
