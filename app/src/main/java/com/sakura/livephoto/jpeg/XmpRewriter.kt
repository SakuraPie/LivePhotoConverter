package com.sakura.livephoto.jpeg

import com.sakura.livephoto.core.LivePhotoErrors
import com.sakura.livephoto.core.LivePhotoException
import com.sakura.livephoto.core.XmpInfo
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

object XmpRewriter {
    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    private const val CAMERA_NS = "http://ns.google.com/photos/1.0/camera/"
    private const val HDRGM_NS = "http://ns.adobe.com/hdr-gain-map/1.0/"
    private const val CONTAINER_NS = "http://ns.google.com/photos/1.0/container/"
    private const val ITEM_NS = "http://ns.google.com/photos/1.0/container/item/"
    private const val OPPO_CAMERA_NS = "http://ns.oplus.com/photos/1.0/camera/"
    private const val VIVO_CAMERA_NS = "http://ns.vivo.com/photos/1.0/camera/"
    private const val XMLNS_NS = XMLConstants.XMLNS_ATTRIBUTE_NS_URI

    private val cameraProperties = listOf(
        "MotionPhoto" to "1",
        "MotionPhotoVersion" to "1",
        "MotionPhotoPresentationTimestampUs" to "0",
        "MicroVideo" to "1",
        "MicroVideoVersion" to "1",
        "MicroVideoOffset" to null,
        "MicroVideoPresentationTimestampUs" to "0"
    )

    fun create(
        motionItemLength: Long,
        gainMapLength: Long?,
        timestampUs: Long = 0,
        includeLegacyFields: Boolean = true
    ): ByteArray {
        val minimalXml = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        return rewrite(
            XMP_HEADER.toByteArray(Charsets.US_ASCII) + minimalXml,
            motionItemLength,
            gainMapLength,
            timestampUs,
            includeLegacyFields
        )
    }

    fun rewrite(
        payload: ByteArray,
        motionItemLength: Long,
        gainMapLength: Long?,
        timestampUs: Long = 0,
        includeLegacyFields: Boolean = true
    ): ByteArray {
        val xml = stripHeader(payload)
        var document = runCatching { parseDocument(xml) }
            .getOrElse { createDocument(xml) }
        var description = findDescription(document)
        if (description == null) {
            document = createDocument(xml)
            description = findDescription(document)
                ?: throw LivePhotoErrors.invalidXmp("Unable to create rdf:Description")
        }
        val root = document.documentElement ?: throw LivePhotoErrors.invalidXmp("Missing XMP root")
        ensureNamespace(root, "rdf", RDF_NS)
        ensureNamespace(root, "Camera", CAMERA_NS)
        ensureNamespace(root, "hdrgm", HDRGM_NS)
        ensureNamespace(root, "Container", CONTAINER_NS)
        ensureNamespace(root, "Item", ITEM_NS)

        description.setAttributeNS(RDF_NS, "rdf:about", "")
        removeCameraPropertyElements(document)
        removeVendorCameraAttributes(description)
        removeLegacyMotionAttributes(description)
        val properties = if (includeLegacyFields) cameraProperties else cameraProperties.take(3)
        properties.forEach { (localName, value) ->
            val actualValue = when {
                localName.endsWith("PresentationTimestampUs") -> timestampUs.toString()
                value != null -> value
                else -> motionItemLength.toString()
            }
            description.setAttributeNS(CAMERA_NS, "Camera:$localName", actualValue)
        }

        val directory = ensureContainerDirectory(document, description)
        val sequence = ensureSequence(document, directory)
        rewriteContainerItems(document, sequence, motionItemLength, gainMapLength)

        val serialized = serialize(document)
        val result = XMP_HEADER.toByteArray(Charsets.US_ASCII) + serialized
        if (result.size > 65_533) {
            throw LivePhotoErrors.invalidXmp("XMP packet exceeds the APP1 limit")
        }
        readInfo(result).also { info ->
            if (info.primaryPhotoCount != 1 || info.motionPhotoCount != 1 ||
                info.motionPhotoLength != motionItemLength
            ) {
                throw LivePhotoErrors.invalidXmp("Rewritten MotionPhoto item is invalid")
            }
            if (gainMapLength != null &&
                (info.gainMapCount != 1 || info.gainMapLength != gainMapLength)
            ) {
                throw LivePhotoErrors.invalidXmp("Rewritten GainMap length is invalid")
            }
        }
        return result
    }

    fun readInfo(payload: ByteArray): XmpInfo {
        val document = parseDocument(stripHeader(payload))
        val items = containerItemElements(document)
        var motionCount = 0
        var motionLength: Long? = null
        var gainMapLength: Long? = null
        var primaryCount = 0
        var gainMapCount = 0
        var timestampUs: Long? = null
        val descriptions = document.getElementsByTagNameNS(RDF_NS, "Description")
        for (index in 0 until descriptions.length) {
            val element = descriptions.item(index) as? Element ?: continue
            val value = element.getAttributeNS(CAMERA_NS, "MotionPhotoPresentationTimestampUs")
                .toLongOrNull()
            if (value != null) {
                timestampUs = value
                break
            }
        }
        items.forEach { item ->
            when (item.getAttributeNS(ITEM_NS, "Semantic")) {
                "MotionPhoto" -> {
                    motionCount++
                    motionLength = item.getAttributeNS(ITEM_NS, "Length").toLongOrNull()
                }

                "GainMap" -> {
                    gainMapCount++
                    val parsed = item.getAttributeNS(ITEM_NS, "Length").toLongOrNull()
                    if (gainMapLength == null || parsed != null) gainMapLength = parsed
                }

                "Primary" -> primaryCount++
            }
        }
        return XmpInfo(
            motionPhotoCount = motionCount,
            motionPhotoLength = motionLength,
            gainMapLength = gainMapLength,
            primaryPhotoCount = primaryCount,
            gainMapCount = gainMapCount,
            motionPhotoTimestampUs = timestampUs
        )
    }

    /**
     * Analysis must not reject an otherwise valid Motion Photo solely because an older XMP
     * packet has trailing NULs or non-standard wrapper processing instructions.
     */
    fun readInfoLenient(payload: ByteArray): XmpInfo {
        return try {
            readInfo(payload)
        } catch (_: LivePhotoException) {
            XmpInfo(motionPhotoCount = 0, motionPhotoLength = null, gainMapLength = null)
        }
    }

    fun validate(payload: ByteArray, expectedMotionLength: Long) {
        val info = readInfo(payload)
        if (info.primaryPhotoCount != 1 || info.motionPhotoCount != 1 ||
            info.motionPhotoLength != expectedMotionLength
        ) {
            throw LivePhotoErrors.invalidXmp("MotionPhoto container validation failed")
        }
    }

    private fun rewriteContainerItems(
        document: Document,
        sequence: Element,
        motionItemLength: Long,
        gainMapLength: Long?
    ) {
        val listItems = childElements(sequence, RDF_NS, "li")
        val primary = mutableListOf<Element>()
        val gainMaps = mutableListOf<Element>()
        val other = mutableListOf<Element>()

        listItems.forEach { listItem ->
            val item = containerItemElements(listItem).firstOrNull()
            when (item?.getAttributeNS(ITEM_NS, "Semantic")) {
                "MotionPhoto" -> Unit
                "Primary" -> {
                    item.setAttributeNS(ITEM_NS, "Item:Length", "0")
                    item.setAttributeNS(ITEM_NS, "Item:Padding", "0")
                    primary += listItem
                }
                "GainMap" -> {
                    if (gainMapLength != null) {
                        item.setAttributeNS(ITEM_NS, "Item:Length", gainMapLength.toString())
                    }
                    gainMaps += listItem
                }

                else -> other += listItem
            }
        }

        while (sequence.firstChild != null) sequence.removeChild(sequence.firstChild)
        sequence.appendChild(primary.firstOrNull() ?: createContainerItem(
            document, "image/jpeg", "Primary", 0
        ))
        if (gainMapLength != null) {
            sequence.appendChild(gainMaps.firstOrNull() ?: createContainerItem(
                document, "image/jpeg", "GainMap", gainMapLength
            ))
        } else {
            gainMaps.firstOrNull()?.let(sequence::appendChild)
        }
        other.forEach(sequence::appendChild)
        sequence.appendChild(createContainerItem(
            document, "video/mp4", "MotionPhoto", motionItemLength
        ))
    }

    private fun createContainerItem(
        document: Document,
        mime: String,
        semantic: String,
        length: Long
    ): Element {
        val listItem = document.createElementNS(RDF_NS, "rdf:li")
        listItem.setAttributeNS(RDF_NS, "rdf:parseType", "Resource")
        val item = document.createElementNS(CONTAINER_NS, "Container:Item")
        item.setAttributeNS(ITEM_NS, "Item:Mime", mime)
        item.setAttributeNS(ITEM_NS, "Item:Semantic", semantic)
        item.setAttributeNS(ITEM_NS, "Item:Length", length.toString())
        item.setAttributeNS(ITEM_NS, "Item:Padding", "0")
        listItem.appendChild(item)
        return listItem
    }

    private fun ensureContainerDirectory(document: Document, description: Element): Element {
        val directories = descendantElements(description, CONTAINER_NS, "Directory")
        if (directories.size > 1) {
            directories.drop(1).forEach { it.parentNode?.removeChild(it) }
        }
        return directories.firstOrNull() ?: run {
            if (description.hasAttributeNS(CONTAINER_NS, "Directory")) {
                description.removeAttributeNS(CONTAINER_NS, "Directory")
            }
            document.createElementNS(CONTAINER_NS, "Container:Directory").also {
                description.appendChild(it)
            }
        }
    }

    private fun ensureSequence(document: Document, directory: Element): Element {
        childElements(directory, RDF_NS, "Seq").firstOrNull()?.let { return it }
        return document.createElementNS(RDF_NS, "rdf:Seq").also(directory::appendChild)
    }

    private fun removeCameraPropertyElements(document: Document) {
        val cameraNodes = document.getElementsByTagNameNS(CAMERA_NS, "*")
        val nodes = (0 until cameraNodes.length).map(cameraNodes::item)
        nodes.forEach { node -> node.parentNode?.removeChild(node) }
    }

    private fun removeVendorCameraAttributes(description: Element) {
        val attributes = description.attributes
        val toRemove = mutableListOf<Pair<String, String>>()
        for (index in 0 until attributes.length) {
            val node = attributes.item(index)
            if (node.namespaceURI == OPPO_CAMERA_NS || node.namespaceURI == VIVO_CAMERA_NS) {
                toRemove += node.namespaceURI to node.localName
            }
        }
        toRemove.forEach { (namespace, localName) ->
            description.removeAttributeNS(namespace, localName)
        }
    }

    private fun removeLegacyMotionAttributes(description: Element) {
        val localNames = setOf(
            "MotionPhoto",
            "MotionPhotoVersion",
            "MotionPhotoPresentationTimestampUs",
            "MicroVideo",
            "MicroVideoVersion",
            "MicroVideoOffset",
            "MicroVideoPresentationTimestampUs"
        )
        localNames.forEach { description.removeAttributeNS(CAMERA_NS, it) }
    }

    private fun ensureNamespace(root: Element, prefix: String, uri: String) {
        if (!root.hasAttributeNS(XMLNS_NS, prefix)) {
            root.setAttributeNS(XMLNS_NS, "xmlns:$prefix", uri)
        }
    }

    private fun stripHeader(payload: ByteArray): ByteArray {
        val header = XMP_HEADER.toByteArray(Charsets.US_ASCII)
        if (payload.size <= header.size ||
            header.indices.any { payload[it] != header[it] }
        ) {
            throw LivePhotoErrors.invalidXmp("Invalid standard XMP header")
        }
        return payload.copyOfRange(header.size, payload.size)
    }

    private fun parseDocument(xml: ByteArray): Document {
        try {
            val normalized = normalizeXml(xml)
            return newDocumentBuilderFactory()
                .newDocumentBuilder()
                .parse(ByteArrayInputStream(normalized))
        } catch (error: Exception) {
            throw LivePhotoErrors.invalidXmp(error.message)
        }
    }

    private fun createDocument(originalXml: ByteArray): Document {
        val factory = newDocumentBuilderFactory()
        val document = factory.newDocumentBuilder().newDocument()
        val root = document.createElementNS("adobe:ns:meta/", "x:xmpmeta")
        root.setAttributeNS(XMLNS_NS, "xmlns:x", "adobe:ns:meta/")
        val rdf = document.createElementNS(RDF_NS, "rdf:RDF")
        val description = document.createElementNS(RDF_NS, "rdf:Description")
        rdf.appendChild(description)
        root.appendChild(rdf)
        document.appendChild(root)

        // Salvage HDR GainMap parameters when the rest of the packet is malformed.
        val sourceText = String(originalXml, Charsets.UTF_8)
        val hdrAttribute = Regex(
            """\b(hdrgm:[A-Za-z_][\w.-]*)\s*=\s*(["'])(.*?)\2""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
        hdrAttribute.findAll(sourceText).forEach { match ->
            description.setAttributeNS(
                HDRGM_NS,
                match.groupValues[1],
                decodeXmlEntities(match.groupValues[3])
            )
        }
        return document
    }

    private fun newDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            trySetFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            trySetFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            trySetFeature("http://xml.org/sax/features/external-general-entities", false)
            trySetFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }

    private fun normalizeXml(xml: ByteArray): ByteArray {
        var text = String(xml, Charsets.UTF_8).replace("\u0000", "")
        val starts = listOf(
            text.indexOf("<?xpacket"),
            text.indexOf("<x:xmpmeta"),
            text.indexOf("<xmpmeta"),
            text.indexOf("<rdf:RDF")
        ).filter { it >= 0 }
        if (starts.isNotEmpty()) {
            text = text.substring(starts.min())
        }
        val packetEnd = text.indexOf("<?xpacket end")
        if (packetEnd >= 0) {
            val close = text.indexOf("?>", packetEnd)
            text = if (close >= 0) text.substring(0, close + 2) else text.substring(0, packetEnd)
        }
        text = text
            .replace(Regex("""<\?xpacket\b[^?]*\?>"""), "")
            .filter { it == '\t' || it == '\n' || it == '\r' || it >= ' ' }
            .trim()
        text = repairBareAmpersands(text)
        return text.toByteArray(Charsets.UTF_8)
    }

    private fun repairBareAmpersands(text: String): String {
        val output = StringBuilder(text.length + 16)
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char != '&') {
                output.append(char)
                index++
                continue
            }
            val semicolon = text.indexOf(';', index + 1)
            val entity = if (semicolon in (index + 1)..minOf(text.length - 1, index + 32)) {
                text.substring(index + 1, semicolon)
            } else {
                null
            }
            if (entity != null && (
                    entity.matches(Regex("""#[0-9]+""")) ||
                        entity.matches(Regex("""#x[0-9A-Fa-f]+""")) ||
                        entity.matches(Regex("""[A-Za-z][A-Za-z0-9._-]*"""))
                    )
            ) {
                output.append('&').append(entity).append(';')
                index = semicolon + 1
            } else {
                output.append("&amp;")
                index++
            }
        }
        return output.toString()
    }

    private fun decodeXmlEntities(value: String): String {
        val named = mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'"
        )
        return Regex("""&(#x[0-9A-Fa-f]+|#[0-9]+|[A-Za-z]+);""").replace(value) { match ->
            val entity = match.groupValues[1]
            when {
                entity.startsWith("#x") ->
                    entity.substring(2).toIntOrNull(16)?.toChar()?.toString() ?: match.value
                entity.startsWith("#") ->
                    entity.substring(1).toIntOrNull()?.toChar()?.toString() ?: match.value
                else -> named[entity] ?: match.value
            }
        }
    }

    private fun DocumentBuilderFactory.trySetFeature(name: String, value: Boolean) {
        try {
            setFeature(name, value)
        } catch (_: Exception) {
            // Android and desktop parsers expose slightly different optional feature sets.
        }
    }

    private fun serialize(document: Document): ByteArray {
        try {
            val transformer = TransformerFactory.newInstance().newTransformer().apply {
                setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                setOutputProperty(OutputKeys.INDENT, "no")
            }
            return ByteArrayOutputStream().use { output ->
                transformer.transform(DOMSource(document), StreamResult(output))
                output.toByteArray()
            }
        } catch (error: Exception) {
            throw LivePhotoErrors.invalidXmp(error.message)
        }
    }

    private fun childElements(parent: Element, namespace: String, localName: String): List<Element> {
        val result = mutableListOf<Element>()
        var child: Node? = parent.firstChild
        while (child != null) {
            if (child is Element &&
                child.namespaceURI == namespace &&
                child.localName == localName
            ) {
                result += child
            }
            child = child.nextSibling
        }
        return result
    }

    private fun findDescription(document: Document): Element? {
        val nodes = document.getElementsByTagNameNS(RDF_NS, "Description")
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.firstOrNull()
    }

    private fun descendantElements(
        parent: Element,
        namespace: String,
        localName: String
    ): List<Element> {
        val nodes = parent.getElementsByTagNameNS(namespace, localName)
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    private fun containerItemElements(parent: Node): List<Element> {
        val result = mutableListOf<Element>()
        listOf(CONTAINER_NS, ITEM_NS).forEach { namespace ->
            val nodes = when (parent) {
                is Document -> parent.getElementsByTagNameNS(namespace, "Item")
                is Element -> parent.getElementsByTagNameNS(namespace, "Item")
                else -> return@forEach
            }
            (0 until nodes.length).mapNotNullTo(result) { nodes.item(it) as? Element }
        }
        return result
    }
}
