package com.lycurg.metavisionfor1c;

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
import java.util.Map;

final class RoleRightsLoader {
    private RoleRightsLoader() {
    }

    // Английский класс (ед. число) из Rights.xml -> русский префикс full_name в metadata_objects.
    private static final Map<String, String> CLASS_EN_TO_RU = Map.ofEntries(
            Map.entry("Catalog", "Справочник"),
            Map.entry("Document", "Документ"),
            Map.entry("InformationRegister", "РегистрСведений"),
            Map.entry("AccumulationRegister", "РегистрНакопления"),
            Map.entry("AccountingRegister", "РегистрБухгалтерии"),
            Map.entry("CalculationRegister", "РегистрРасчетов"),
            Map.entry("Enum", "Перечисление"),
            Map.entry("Constant", "Константа"),
            Map.entry("Report", "Отчет"),
            Map.entry("DataProcessor", "Обработка"),
            Map.entry("ChartOfAccounts", "ПланСчетов"),
            Map.entry("ChartOfCharacteristicTypes", "ПланВидовХарактеристик"),
            Map.entry("ChartOfCalculationTypes", "ПланВидовРасчета"),
            Map.entry("ExchangePlan", "ПланОбмена"),
            Map.entry("BusinessProcess", "БизнесПроцесс"),
            Map.entry("Task", "Задача"),
            Map.entry("DocumentJournal", "ЖурналДокументов"),
            Map.entry("CommonAttribute", "ОбщийРеквизит"),
            Map.entry("FilterCriterion", "КритерийОтбора"),
            Map.entry("SettingsStorage", "ХранилищеНастроек"),
            Map.entry("WebService", "ВебСервис"),
            Map.entry("HTTPService", "HTTPService"),
            Map.entry("DefinedType", "ОпределяемыйТип")
    );

    static int saveRoles(File configDir, Connection conn) {
        File rolesDir = new File(configDir, "Roles");
        if (!rolesDir.isDirectory()) {
            return 0;
        }
        File[] files = rolesDir.listFiles((dir, name) -> name.toLowerCase().endsWith(".xml"));
        if (files == null || files.length == 0) {
            return 0;
        }

        int saved = 0;
        try {
            MetadataDbManager.clearRoles(conn);
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();

            for (File file : files) {
                String roleName = file.getName().replaceFirst("\\.xml$", "");
                try {
                    Document roleDoc = builder.parse(file);
                    roleDoc.getDocumentElement().normalize();
                    RoleMeta meta = extractRoleMeta(roleName, roleDoc.getDocumentElement());

                    File rightsFile = new File(rolesDir, roleName + File.separator + "Ext" + File.separator + "Rights.xml");
                    Rights rights = rightsFile.isFile()
                            ? parseRights(builder.parse(rightsFile).getDocumentElement())
                            : Rights.empty();

                    long roleId = MetadataDbManager.saveRole(conn, meta.name(), meta.synonym(), meta.uuid(),
                            meta.comment(), rights.setForNewObjects(), rights.setForAttributesByDefault(),
                            rights.independentRightsOfChildObjects());
                    if (roleId < 0) {
                        continue;
                    }

                    for (RightEntry entry : rights.entries()) {
                        MetadataDbManager.saveRoleRight(conn, roleId, entry.objectName(),
                                normalizeToRu(entry.objectName()), entry.rightName(), entry.value(),
                                entry.restriction() != null, entry.restriction());
                    }

                    saved++;
                    FileIndexService.markIndexed(conn, file, "xml");
                } catch (Exception e) {
                    System.err.println("⚠️ Ошибка разбора роли " + file.getName() + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("⚠️ Ошибка загрузки ролей: " + e.getMessage());
        }
        return saved;
    }

    private static RoleMeta extractRoleMeta(String fallbackName, Element root) {
        Element properties = firstChildByName(root, "Properties");
        String name = properties != null ? firstChildText(properties, "Name") : null;
        String synonym = properties != null ? extractSynonym(firstChildByName(properties, "Synonym")) : null;
        String comment = properties != null ? firstChildText(properties, "Comment") : null;
        String uuid = null;
        Element role = firstChildByName(root, "Role");
        if (role != null) {
            uuid = role.getAttribute("uuid");
            if (uuid != null && uuid.isBlank()) {
                uuid = null;
            }
        }
        return new RoleMeta(name == null || name.isBlank() ? fallbackName : name, synonym, uuid, comment);
    }

    private static Rights parseRights(Element root) {
        boolean setForNewObjects = "true".equalsIgnoreCase(firstChildText(root, "setForNewObjects"));
        boolean setForAttributesByDefault = "true".equalsIgnoreCase(firstChildText(root, "setForAttributesByDefault"));
        boolean independentRights = "true".equalsIgnoreCase(firstChildText(root, "independentRightsOfChildObjects"));

        List<RightEntry> entries = new ArrayList<>();
        for (Element objectEl : childrenByName(root, "object")) {
            String objectName = firstChildText(objectEl, "name");
            if (objectName == null || objectName.isBlank()) {
                continue;
            }
            for (Element rightEl : childrenByName(objectEl, "right")) {
                String rightName = firstChildText(rightEl, "name");
                if (rightName == null || rightName.isBlank()) {
                    continue;
                }
                boolean value = "true".equalsIgnoreCase(firstChildText(rightEl, "value"));
                String restriction = extractRestriction(rightEl);
                entries.add(new RightEntry(objectName.trim(), rightName.trim(), value, restriction));
            }
        }
        return new Rights(setForNewObjects, setForAttributesByDefault, independentRights, entries);
    }

    private static String extractRestriction(Element rightEl) {
        Element restriction = firstChildByName(rightEl, "restrictionByCondition");
        if (restriction == null) {
            return null;
        }
        String condition = firstChildText(restriction, "condition");
        if (condition != null && !condition.isBlank()) {
            return condition.trim();
        }
        String text = restriction.getTextContent();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static String extractSynonym(Element synonym) {
        if (synonym == null) {
            return null;
        }
        // Локализованный синоним: v8:item/v8:content. Берём первый непустой content.
        for (Element item : children(synonym)) {
            if (simpleName(item).equals("item")) {
                String content = firstChildText(item, "content");
                if (content != null && !content.isBlank()) {
                    return content.trim();
                }
            }
        }
        String text = synonym.getTextContent();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static String normalizeToRu(String objectName) {
        int dot = objectName.indexOf('.');
        if (dot <= 0 || dot >= objectName.length() - 1) {
            return null;
        }
        String classEn = objectName.substring(0, dot);
        String rest = objectName.substring(dot + 1);
        String classRu = CLASS_EN_TO_RU.get(classEn);
        return classRu == null ? null : classRu + "." + rest;
    }

    // ── DOM-хелперы (паттерн EventSubscriptionLoader) ──

    private static Element firstChildByName(Element parent, String name) {
        if (parent == null) {
            return null;
        }
        for (Element child : children(parent)) {
            if (simpleName(child).equals(name)) {
                return child;
            }
        }
        return null;
    }

    private static List<Element> childrenByName(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        if (parent == null) {
            return result;
        }
        for (Element child : children(parent)) {
            if (simpleName(child).equals(name)) {
                result.add(child);
            }
        }
        return result;
    }

    private static String firstChildText(Element parent, String name) {
        Element child = firstChildByName(parent, name);
        if (child == null) {
            return null;
        }
        String text = child.getTextContent();
        return text == null ? null : text.trim();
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

    private record RoleMeta(String name, String synonym, String uuid, String comment) {
    }

    private record RightEntry(String objectName, String rightName, boolean value, String restriction) {
    }

    private record Rights(boolean setForNewObjects, boolean setForAttributesByDefault,
                          boolean independentRightsOfChildObjects, List<RightEntry> entries) {
        static Rights empty() {
            return new Rights(false, false, false, new ArrayList<>());
        }
    }
}
