package io.github.brianm998.keylapse.engine.adobe

import org.w3c.dom.Attr
import org.w3c.dom.Comment
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ProcessingInstruction
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

class XmpParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * An XMP packet held as a namespace-aware DOM. Only the Camera Raw values the caller sets are touched;
 * every other namespace, element, attribute and nested structure stays as it was parsed.
 */
class XmpDocument private constructor(private val doc: Document) {

    /** Every `rdf:Description` element, in document order. */
    private fun descriptions(): List<Element> {
        val list = doc.getElementsByTagNameNS(RDF, "Description")
        return (0 until list.length).map { list.item(it) as Element }
    }

    private sealed interface Spot {
        fun remove()
    }

    private class AttrSpot(val owner: Element, val attr: Attr) : Spot {
        override fun remove() { owner.removeAttributeNode(attr) }
    }

    private class ElemSpot(val owner: Element, val element: Element) : Spot {
        override fun remove() { owner.removeChild(element) }
    }

    private fun spots(ns: String, local: String): List<Spot> = descriptions().flatMap { d ->
        val found = mutableListOf<Spot>()
        d.getAttributeNodeNS(ns, local)?.let { found += AttrSpot(d, it) }
        var child = d.firstChild
        while (child != null) {
            if (child is Element && child.namespaceURI == ns && child.localName == local) found += ElemSpot(d, child)
            child = child.nextSibling
        }
        found
    }

    /** The value, whether stored as an attribute or as an element. The first occurrence wins. */
    fun get(ns: String, local: String): String? = when (val s = spots(ns, local).firstOrNull()) {
        null -> null
        is AttrSpot -> s.attr.value
        is ElemSpot -> s.element.textContent
    }

    /** Replaces the value where it already is and removes any other occurrence. New values become attributes. */
    fun set(ns: String, preferredPrefix: String, local: String, value: String) {
        val found = spots(ns, local)
        val first = found.firstOrNull()
        found.drop(1).forEach { it.remove() }
        when (first) {
            is AttrSpot -> first.attr.value = value
            is ElemSpot -> {
                while (first.element.firstChild != null) first.element.removeChild(first.element.firstChild)
                first.element.appendChild(doc.createTextNode(value))
            }
            null -> {
                val target = descriptions().firstOrNull() ?: throw XmpParseException("No rdf:Description in the sidecar")
                val prefix = target.lookupPrefix(ns) ?: run {
                    target.setAttributeNS(XMLNS, "xmlns:$preferredPrefix", ns)
                    preferredPrefix
                }
                target.setAttributeNS(ns, "$prefix:$local", value)
            }
        }
    }

    fun remove(ns: String, local: String) {
        spots(ns, local).forEach { it.remove() }
    }

    /** The packet with its xpacket wrapper, as text. */
    fun serialize(): String {
        val root = doc.documentElement
        val transformer = TransformerFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }.newTransformer()
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        transformer.setOutputProperty(OutputKeys.INDENT, "no")
        val body = StringWriter().also { transformer.transform(DOMSource(root), StreamResult(it)) }.toString()

        fun outside(node: Node): String? = when (node) {
            is ProcessingInstruction -> "<?${node.target}${if (node.data.isNullOrEmpty()) "" else " " + node.data}?>"
            is Comment -> "<!--${node.data}-->"
            else -> null
        }
        val before = StringBuilder()
        val after = StringBuilder()
        var seenRoot = false
        var n = doc.firstChild
        while (n != null) {
            if (n === root) seenRoot = true else outside(n)?.let { (if (seenRoot) after else before).append(it).append('\n') }
            n = n.nextSibling
        }
        return before.toString() + body + "\n" + after.toString()
    }

    companion object {
        const val RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
        const val CRS = "http://ns.adobe.com/camera-raw-settings/1.0/"
        private const val XMLNS = "http://www.w3.org/2000/xmlns/"

        /** Parses with DTDs and external entities refused. */
        fun parse(bytes: ByteArray): XmpDocument {
            try {
                val factory = DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                    isXIncludeAware = false
                    isExpandEntityReferences = false
                    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    setFeature("http://xml.org/sax/features/external-general-entities", false)
                    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                    setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                    setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                    setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                }
                val builder = factory.newDocumentBuilder()
                builder.setEntityResolver { _, _ -> throw XmpParseException("External entities are refused") }
                builder.setErrorHandler(null)
                return XmpDocument(builder.parse(InputSource(ByteArrayInputStream(bytes))))
            } catch (e: XmpParseException) {
                throw e
            } catch (e: Exception) {
                throw XmpParseException("Cannot read the XMP: ${e.message}", e)
            }
        }

        fun parse(text: String): XmpDocument = parse(text.toByteArray(Charsets.UTF_8))
    }
}
