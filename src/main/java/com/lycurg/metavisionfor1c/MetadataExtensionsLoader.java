package com.lycurg.metavisionfor1c;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Дополнительные сущности метаданных: UUID объекта, значения перечислений,
 * предопределённые элементы, HTTP-шаблоны/методы, элементы форм.
 */
final class MetadataExtensionsLoader {
    private static final String[] MDO_ROOT_TAGS = {
            "Document", "Catalog", "Enum", "InformationRegister", "AccumulationRegister",
            "AccountingRegister", "CalculationRegister", "Report", "DataProcessor", "Constant",
            "ExchangePlan", "DocumentJournal", "SettingsStorage", "WebService", "HTTPService",
            "CommonModule", "CommonForm", "CommonCommand", "CommonAttribute", "DefinedType",
            "ChartOfAccounts", "ChartOfCharacteristicTypes", "ChartOfCalculationTypes",
            "BusinessProcess", "Task", "FilterCriterion"
    };

    private MetadataExtensionsLoader() {
    }

    static void saveExtensions(int objectId, String objectFullName, String objectType,
                               File objectDir, Connection conn) throws SQLException {
        File xmlFile = new File(objectDir.getParentFile(), objectDir.getName() + ".xml");
        if (xmlFile.isFile()) {
            try {
                DocumentBuilder builder = documentBuilder();
                Document document = builder.parse(xmlFile);
                document.getDocumentElement().normalize();
                String uuid = extractObjectUuid(document.getDocumentElement());
                if (uuid != null) {
                    MetadataDbManager.updateObjectUuid(conn, objectId, uuid);
                }
                if ("Enums".equals(objectType)) {
                    saveEnumValues(objectId, objectFullName, document.getDocumentElement(), conn);
                }
                if ("HTTPServices".equals(objectType) || "WebServices".equals(objectType)) {
                    saveHttpService(objectId, objectFullName, document.getDocumentElement(), conn);
                }
            } catch (Exception e) {
                System.err.println("⚠️ Ошибка расширений метаданных " + objectFullName + ": " + e.getMessage());
            }
        }
        savePredefinedItems(objectId, objectFullName, objectDir, conn);
        saveFormElements(objectId, objectDir, conn);
    }

    private static void saveEnumValues(int objectId, String objectFullName, Element root,
                                       Connection conn) throws SQLException {
        Element childObjects = firstDirectChildByName(root, "ChildObjects");
        if (childObjects == null) {
            childObjects = firstDescendantByName(root, "ChildObjects");
        }
        if (childObjects == null) {
            return;
        }
        for (Element child : children(childObjects)) {
            if (!"EnumValue".equals(simpleName(child))) {
                continue;
            }
            Element properties = firstDirectChildByName(child, "Properties");
            if (properties == null) {
                continue;
            }
            String valueName = textOf(firstDirectChildByName(properties, "Name"));
            if (valueName == null || valueName.isBlank()) {
                continue;
            }
            MetadataDbManager.saveEnumValue(conn, objectId, objectFullName, valueName, child.getAttribute("uuid"));
        }
    }

    private static void savePredefinedItems(int objectId, String objectFullName, File objectDir,
                                            Connection conn) throws SQLException {
        File predefinedFile = new File(objectDir, "Ext/Predefined.xml");
        if (!predefinedFile.isFile()) {
            return;
        }
        try {
            DocumentBuilder builder = documentBuilder();
            Document document = builder.parse(predefinedFile);
            document.getDocumentElement().normalize();
            List<Element> items = new ArrayList<>();
            collectPredefinedItems(document.getDocumentElement(), items);
            for (Element item : items) {
                String name = textOf(firstDirectChildByName(item, "Name"));
                if (name == null || name.isBlank()) {
                    continue;
                }
                String uuid = item.getAttribute("id");
                if (uuid == null || uuid.isBlank()) {
                    uuid = item.getAttribute("uuid");
                }
                MetadataDbManager.savePredefinedItem(conn, objectId, objectFullName, name, uuid);
            }
        } catch (Exception e) {
            System.err.println("⚠️ Ошибка Predefined.xml " + objectFullName + ": " + e.getMessage());
        }
    }

    private static void saveHttpService(int objectId, String objectFullName, Element root,
                                        Connection conn) throws SQLException {
        Element mdo = findMdoRoot(root);
        if (mdo == null) {
            return;
        }
        Element childObjects = firstDirectChildByName(mdo, "ChildObjects");
        if (childObjects == null) {
            return;
        }
        for (Element templateNode : children(childObjects)) {
            if (!"URLTemplate".equals(simpleName(templateNode))) {
                continue;
            }
            Element properties = firstDirectChildByName(templateNode, "Properties");
            if (properties == null) {
                continue;
            }
            String templateName = textOf(firstDirectChildByName(properties, "Name"));
            if (templateName == null || templateName.isBlank()) {
                continue;
            }
            String templatePath = textOf(firstDirectChildByName(properties, "Template"));
            long templateId = MetadataDbManager.saveHttpUrlTemplate(conn, objectId, objectFullName,
                    templateName, templatePath, templateNode.getAttribute("uuid"));
            Element methodsContainer = firstDirectChildByName(templateNode, "ChildObjects");
            if (methodsContainer == null) {
                continue;
            }
            for (Element methodNode : children(methodsContainer)) {
                if (!"Method".equals(simpleName(methodNode))) {
                    continue;
                }
                Element mprops = firstDirectChildByName(methodNode, "Properties");
                if (mprops == null) {
                    continue;
                }
                String methodName = textOf(firstDirectChildByName(mprops, "Name"));
                if (methodName == null || methodName.isBlank()) {
                    continue;
                }
                MetadataDbManager.saveHttpMethod(conn, templateId, methodName,
                        textOf(firstDirectChildByName(mprops, "HTTPMethod")),
                        textOf(firstDirectChildByName(mprops, "Handler")),
                        methodNode.getAttribute("uuid"));
            }
        }
    }

    private static void saveFormElements(int objectId, File objectDir, Connection conn) throws SQLException {
        File formsDir = new File(objectDir, "Forms");
        if (!formsDir.isDirectory()) {
            return;
        }
        File[] formDirs = formsDir.listFiles(File::isDirectory);
        if (formDirs == null) {
            return;
        }
        for (File formDir : formDirs) {
            File formXml = new File(formsDir, formDir.getName() + ".xml");
            if (!formXml.isFile()) {
                formXml = new File(formDir, "Ext/Form.xml");
            }
            if (!formXml.isFile()) {
                continue;
            }
            Long formId = MetadataDbManager.findFormId(conn, objectId, formDir.getName());
            if (formId == null) {
                continue;
            }
            try {
                DocumentBuilder builder = documentBuilder();
                Document document = builder.parse(formXml);
                document.getDocumentElement().normalize();
                List<FormElementInfo> elements = new ArrayList<>();
                collectFormElements(document.getDocumentElement(), null, elements);
                for (FormElementInfo element : elements) {
                    MetadataDbManager.saveFormElement(conn, formId, element.name(), element.type(),
                            element.dataPath(), element.parentName());
                }
            } catch (Exception e) {
                System.err.println("⚠️ Ошибка элементов формы " + formDir.getName() + ": " + e.getMessage());
            }
        }
    }

    private static String extractObjectUuid(Element root) {
        for (Element child : children(root)) {
            String tag = simpleName(child);
            for (String mdoTag : MDO_ROOT_TAGS) {
                if (mdoTag.equals(tag)) {
                    String uuid = child.getAttribute("uuid");
                    return uuid == null || uuid.isBlank() ? null : uuid;
                }
            }
        }
        return null;
    }

    private static Element findMdoRoot(Element root) {
        for (Element child : children(root)) {
            String tag = simpleName(child);
            for (String mdoTag : MDO_ROOT_TAGS) {
                if (mdoTag.equals(tag)) {
                    return child;
                }
            }
        }
        return null;
    }

    private static void collectPredefinedItems(Element element, List<Element> items) {
        for (Element child : children(element)) {
            if ("Item".equals(simpleName(child))) {
                items.add(child);
            }
            collectPredefinedItems(child, items);
        }
    }

    private static void collectFormElements(Element element, String parentName, List<FormElementInfo> elements) {
        String name = element.getAttribute("name");
        String id = element.getAttribute("id");
        if (name != null && !name.isBlank() && id != null && !id.isBlank()
                && !"Form".equals(simpleName(element))) {
            String dataPath = textOf(firstDirectChildByName(element, "DataPath"));
            elements.add(new FormElementInfo(name, simpleName(element), dataPath, parentName));
        }
        String nextParent = element.getAttribute("name");
        if (nextParent == null || nextParent.isBlank()) {
            nextParent = parentName;
        }
        for (Element child : children(element)) {
            collectFormElements(child, nextParent, elements);
        }
    }

    private static DocumentBuilder documentBuilder() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder();
    }

    private static Element firstDirectChildByName(Element parent, String name) {
        for (Element child : children(parent)) {
            if (name.equals(simpleName(child))) {
                return child;
            }
        }
        return null;
    }

    private static Element firstDescendantByName(Element parent, String name) {
        for (Element child : children(parent)) {
            if (name.equals(simpleName(child))) {
                return child;
            }
            Element nested = firstDescendantByName(child, name);
            if (nested != null) {
                return nested;
            }
        }
        return null;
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

    private static String textOf(Element element) {
        if (element == null) {
            return null;
        }
        String text = element.getTextContent();
        return text == null ? null : text.trim();
    }

    private static String simpleName(Element element) {
        String name = element.getLocalName();
        if (name == null || name.isBlank()) {
            name = element.getNodeName();
        }
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private record FormElementInfo(String name, String type, String dataPath, String parentName) {
    }
}
