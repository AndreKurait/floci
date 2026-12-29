package io.floci.aws.services.iam;

import io.floci.aws.core.common.XmlParser;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.ArrayList;
import java.util.List;

final class SAMLXml {
    private SAMLXml() {
    }

    static Document document(String xml) throws Exception {
        return XmlParser.parseDocument(xml);
    }

    static String text(Document document, String localName) {
        NodeList nodes = document.getElementsByTagNameNS("*", localName);
        if (nodes.getLength() == 0) {
            return null;
        }
        return nodes.item(0).getTextContent().trim();
    }

    static String text(Node parent, String namespace, String localName) {
        NodeList nodes = ((Element) parent).getElementsByTagNameNS(namespace, localName);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().trim();
    }

    /**
     * The first child element of that name. Never a deeper descendant: the enveloped signature
     * leaves its own {@code ds:Signature} out of the digest, so an element placed inside it is
     * not signed.
     */
    static Element child(Node parent, String namespace, String local) {
        if (parent == null) {
            return null;
        }
        List<Element> elements = children(parent, namespace, local);
        return elements.isEmpty() ? null : elements.get(0);
    }

    static List<Element> children(Node parent, String namespace, String local) {
        List<Element> elements = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && namespace.equals(element.getNamespaceURI())
                    && local.equals(element.getLocalName())) {
                elements.add(element);
            }
        }
        return elements;
    }
}
