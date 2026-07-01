package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

final class EventSubscriptionLoader {
    private EventSubscriptionLoader() {
    }

    static int saveEventSubscriptions(File configDir, Connection conn) {
        File subscriptionsDir = new File(configDir, "EventSubscriptions");
        if (!subscriptionsDir.isDirectory()) {
            return 0;
        }
        File[] files = subscriptionsDir.listFiles((dir, name) -> name.toLowerCase().endsWith(".xml"));
        if (files == null || files.length == 0) {
            return 0;
        }

        int saved = 0;
        try {
            MetadataDbManager.clearEventSubscriptions(conn);
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            for (File file : files) {
                try {
                    Document document = builder.parse(file);
                    document.getDocumentElement().normalize();
                    Subscription subscription = extractSubscription(file, document.getDocumentElement());
                    if (subscription.handlerModule() == null || subscription.handlerProc() == null) {
                        continue;
                    }
                    MetadataDbManager.saveEventSubscription(conn,
                            subscription.name(),
                            subscription.event(),
                            subscription.handlerModule(),
                            subscription.handlerProc(),
                            new JSONArray(subscription.sources()).toString());
                    saved++;
                    FileIndexService.markIndexed(conn, file, "xml");
                } catch (Exception e) {
                    System.err.println("⚠️ Ошибка разбора подписки " + file.getName() + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("⚠️ Ошибка загрузки подписок на события: " + e.getMessage());
        }
        return saved;
    }

    private static Subscription extractSubscription(File file, Element root) {
        String baseName = file.getName().replaceFirst("\\.xml$", "");
        String name = firstTextByNames(root, List.of("Name", "name"));
        String event = firstTextContaining(root, "Event");
        String handler = firstTextContaining(root, "Handler");
        String handlerModule = null;
        String handlerProc = null;
        if (handler != null) {
            String normalized = handler.replace("cfg:", "").trim();
            int dot = normalized.lastIndexOf('.');
            if (dot > 0 && dot < normalized.length() - 1) {
                handlerModule = normalized.substring(0, dot);
                handlerProc = normalized.substring(dot + 1);
            } else {
                handlerProc = normalized;
            }
        }
        if (handlerModule == null) {
            handlerModule = firstTextContaining(root, "Module");
        }
        if (handlerProc == null) {
            handlerProc = firstTextContaining(root, "Method");
        }
        List<String> sources = new ArrayList<>();
        collectSources(root, sources);
        return new Subscription(
                name == null || name.isBlank() ? baseName : name,
                event == null || event.isBlank() ? "unknown" : event,
                handlerModule,
                handlerProc,
                sources);
    }

    private static String firstTextByNames(Element element, List<String> names) {
        for (Element child : children(element)) {
            if (names.contains(simpleName(child))) {
                String text = child.getTextContent();
                if (text != null && !text.isBlank()) {
                    return text.trim();
                }
            }
            String nested = firstTextByNames(child, names);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static String firstTextContaining(Element element, String token) {
        for (Element child : children(element)) {
            if (simpleName(child).toLowerCase().contains(token.toLowerCase())) {
                String text = child.getTextContent();
                if (text != null && !text.isBlank()) {
                    return text.trim();
                }
            }
            String nested = firstTextContaining(child, token);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static void collectSources(Element element, List<String> sources) {
        String name = simpleName(element);
        if (name.toLowerCase().contains("source")) {
            String text = element.getTextContent();
            if (text != null && !text.isBlank()) {
                sources.add(text.trim());
            }
        }
        for (Element child : children(element)) {
            collectSources(child, sources);
        }
    }

    private static List<Element> children(Element element) {
        List<Element> result = new ArrayList<>();
        NodeList nodes = element.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element child) {
                result.add(child);
            }
        }
        return result;
    }

    private static String simpleName(Element element) {
        String name = element.getLocalName();
        if (name == null || name.isBlank()) {
            name = element.getNodeName();
        }
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private record Subscription(String name, String event, String handlerModule,
                                String handlerProc, List<String> sources) {
    }
}
