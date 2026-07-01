package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.File;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads object XML and stores structural metadata dependencies:
 * attributes, tabular sections, register dimensions/resources.
 */
public class MetadataStructureLoader {

    private static final ThreadLocal<DocumentBuilder> DOCUMENT_BUILDER =
            ThreadLocal.withInitial(MetadataStructureLoader::createDocumentBuilder);

    private static final Map<String, String> REF_TYPE_TO_RU = Map.ofEntries(
            Map.entry("CatalogRef", "Справочник"),
            Map.entry("DocumentRef", "Документ"),
            Map.entry("EnumRef", "Перечисление"),
            Map.entry("InformationRegisterRecord", "РегистрСведений"),
            Map.entry("InformationRegisterRecordSet", "РегистрСведений"),
            Map.entry("AccumulationRegisterRecordSet", "РегистрНакопления"),
            Map.entry("AccountingRegisterRecordSet", "РегистрБухгалтерии"),
            Map.entry("CalculationRegisterRecordSet", "РегистрРасчетов"),
            Map.entry("ChartOfAccountsRef", "ПланСчетов"),
            Map.entry("ChartOfCharacteristicTypesRef", "ПланВидовХарактеристик"),
            Map.entry("ChartOfCalculationTypesRef", "ПланВидовРасчета"),
            Map.entry("BusinessProcessRef", "БизнесПроцесс"),
            Map.entry("TaskRef", "Задача"),
            Map.entry("ExchangePlanRef", "ПланОбмена"),
            Map.entry("DefinedType", "ОпределяемыйТип")
    );

    public static void saveObjectStructure(int objectId, String objectFullName,
                                           File objectDir, Connection conn) throws SQLException {
        File xmlFile = new File(objectDir.getParentFile(), objectDir.getName() + ".xml");
        if (!xmlFile.isFile()) {
            return;
        }

        try {
            FileIndexService.FileFingerprint fingerprint = FileIndexService.fingerprint(xmlFile);
            boolean current = MetadataDbManager.isFileIndexCurrent(conn,
                    fingerprint.path(), fingerprint.contentHash(),
                    fingerprint.mtime(), fingerprint.fileSize(), "java");
            if (current && MetadataDbManager.objectHasMetadataStructure(conn, objectId)) {
                return;
            }

            Document document = DOCUMENT_BUILDER.get().parse(xmlFile);
            document.getDocumentElement().normalize();

            MetadataDbManager.clearObjectMetadataStructure(conn, objectId);
            MetadataDbManager.clearObjectExtensions(conn, objectId);

            Element rootChildObjects = firstDirectChildByName(document.getDocumentElement(), "ChildObjects");
            if (rootChildObjects == null) {
                rootChildObjects = firstDescendantByName(document.getDocumentElement(), "ChildObjects");
            }
            if (rootChildObjects != null) {
                parseChildObjects(objectId, objectFullName, rootChildObjects, null, conn);
            }

            saveForms(objectId, objectFullName, objectDir, conn);
            MetadataExtensionsLoader.saveExtensions(objectId, objectFullName, objectTypeFromDir(objectDir), objectDir, conn);
            MetadataDbManager.upsertFileIndex(conn, fingerprint.path(), fingerprint.contentHash(),
                    null, fingerprint.mtime(), fingerprint.fileSize(), "xml", "java");
        } catch (Exception e) {
            System.err.println("⚠️ Ошибка разбора структуры метаданных " + objectFullName + ": " + e.getMessage());
        }
    }

    private static String objectTypeFromDir(File objectDir) {
        File parent = objectDir.getParentFile();
        return parent == null ? "" : parent.getName();
    }

    private static DocumentBuilder createDocumentBuilder() {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            return factory.newDocumentBuilder();
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("Не удалось настроить XML parser", e);
        }
    }

    public static int linkTargets(Connection conn) throws SQLException {
        return MetadataDbManager.linkMetadataDependencyTargets(conn);
    }

    private static void saveForms(int objectId, String objectFullName, File objectDir,
                                  Connection conn) throws Exception {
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
            JSONArray handlers = extractFormHandlers(formXml);
            MetadataDbManager.saveMetadataForm(conn, objectId, objectFullName,
                    formDir.getName(), handlers.toString());
        }
    }

    private static JSONArray extractFormHandlers(File formXml) throws Exception {
        JSONArray handlers = new JSONArray();
        Document document = DOCUMENT_BUILDER.get().parse(formXml);
        document.getDocumentElement().normalize();
        collectHandlers(document.getDocumentElement(), handlers);
        return handlers;
    }

    private static void collectHandlers(Element element, JSONArray handlers) {
        String elementName = simpleName(element);
        if (elementName.toLowerCase().contains("handler")) {
            String value = element.getTextContent();
            if (value != null && !value.isBlank()) {
                handlers.put(new JSONObject()
                        .put("event", elementName)
                        .put("handler", value.trim()));
            }
        }
        for (Element child : directElementChildren(element)) {
            collectHandlers(child, handlers);
        }
    }

    private static void parseChildObjects(int objectId, String objectFullName, Element childObjects,
                                          String containerPath, Connection conn) throws SQLException {
        for (Element child : directElementChildren(childObjects)) {
            String nodeName = simpleName(child);
            switch (nodeName) {
                case "Attribute" -> saveTypedField(objectId, objectFullName, child, containerPath,
                        "Реквизит", fieldPath(containerPath, fieldName(child)), conn);
                case "Dimension" -> saveTypedField(objectId, objectFullName, child, containerPath,
                        "Измерение", fieldPath(containerPath, fieldName(child)), conn);
                case "Resource" -> saveTypedField(objectId, objectFullName, child, containerPath,
                        "Ресурс", fieldPath(containerPath, fieldName(child)), conn);
                case "TabularSection" -> saveTabularSection(objectId, objectFullName, child, conn);
                default -> {
                    // Forms, commands and other child objects are handled elsewhere.
                }
            }
        }
    }

    private static void saveTabularSection(int objectId, String objectFullName,
                                           Element tabularSection, Connection conn) throws SQLException {
        String name = fieldName(tabularSection);
        if (name == null || name.isBlank()) {
            return;
        }

        MetadataDbManager.saveMetadataField(conn, objectId, objectFullName, null,
                "ТабличнаяЧасть", name, name, null, null);

        Element childObjects = firstDirectChildByName(tabularSection, "ChildObjects");
        if (childObjects != null) {
            parseChildObjects(objectId, objectFullName, childObjects, name, conn);
        }
    }

    private static void saveTypedField(int objectId, String objectFullName, Element field,
                                       String containerPath, String fieldKind, String fullPath,
                                       Connection conn) throws SQLException {
        String name = fieldName(field);
        if (name == null || name.isBlank()) {
            return;
        }

        List<String> typeNames = typeNames(field);
        if (typeNames.isEmpty()) {
            MetadataDbManager.saveMetadataField(conn, objectId, objectFullName, containerPath,
                    fieldKind, name, fullPath, null, null);
            return;
        }

        for (String typeName : typeNames) {
            String targetFullName = targetFullName(typeName);
            MetadataDbManager.saveMetadataField(conn, objectId, objectFullName, containerPath,
                    fieldKind, name, fullPath, typeName, targetFullName);
            if (targetFullName != null) {
                MetadataDbManager.saveMetadataDependency(conn, objectId, objectFullName,
                        targetFullName, relationKind(fieldKind, containerPath), fullPath, typeName);
            }
        }
    }

    private static String relationKind(String fieldKind, String containerPath) {
        if (containerPath != null && !containerPath.isBlank()) {
            return "ТЧ." + containerPath;
        }
        return fieldKind;
    }

    private static String fieldPath(String containerPath, String fieldName) {
        if (containerPath == null || containerPath.isBlank()) {
            return fieldName;
        }
        return containerPath + "." + fieldName;
    }

    private static String fieldName(Element field) {
        Element properties = firstDirectChildByName(field, "Properties");
        if (properties == null) {
            return null;
        }
        return directText(properties, "Name");
    }

    private static List<String> typeNames(Element field) {
        List<String> result = new ArrayList<>();
        Element properties = firstDirectChildByName(field, "Properties");
        if (properties == null) {
            return result;
        }
        Element type = firstDirectChildByName(properties, "Type");
        if (type == null) {
            return result;
        }
        collectTypeTags(type, result);
        return result;
    }

    private static void collectTypeTags(Element root, List<String> result) {
        NodeList nodes = root.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element element) {
                String name = simpleName(element);
                if ("Type".equals(name) || "TypeSet".equals(name)) {
                    String value = element.getTextContent();
                    if (value != null && !value.isBlank()) {
                        result.add(value.trim());
                    }
                } else {
                    collectTypeTags(element, result);
                }
            }
        }
    }

    private static String targetFullName(String typeName) {
        if (typeName == null) {
            return null;
        }
        String value = typeName.trim();
        if (value.startsWith("cfg:")) {
            value = value.substring(4);
        }
        int dot = value.indexOf('.');
        if (dot <= 0 || dot == value.length() - 1) {
            return null;
        }
        String prefix = value.substring(0, dot);
        String objectName = value.substring(dot + 1);
        String ruType = REF_TYPE_TO_RU.get(prefix);
        if (ruType == null) {
            return null;
        }
        return ruType + "." + objectName;
    }

    private static Element firstDirectChildByName(Element parent, String name) {
        for (Element child : directElementChildren(parent)) {
            if (name.equals(simpleName(child))) {
                return child;
            }
        }
        return null;
    }

    private static Element firstDescendantByName(Element parent, String name) {
        for (Element child : directElementChildren(parent)) {
            if (name.equals(simpleName(child))) {
                return child;
            }
            Element found = firstDescendantByName(child, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String directText(Element parent, String name) {
        Element child = firstDirectChildByName(parent, name);
        return child == null ? null : child.getTextContent().trim();
    }

    private static List<Element> directElementChildren(Element parent) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element) {
                result.add(element);
            }
        }
        return result;
    }

    private static String simpleName(Node node) {
        String name = node.getNodeName();
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }
}
