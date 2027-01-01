package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Channel;
import io.relaydesk.domain.Template;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

final class TemplateCatalog {
    private TemplateCatalog() {}

    // Keep translations out of the public API and saved snapshots.
    private record Entry(String id, int version, Channel channel, Template.DateVariable dateVariable,
                         String name, String nameEn, String content, String contentEn) {
        Template template() {
            if (nameEn == null || nameEn.isBlank() || contentEn == null || contentEn.isBlank()) {
                throw new IllegalArgumentException("缺少英文模板文案：" + id);
            }
            return new Template(id, name, channel, content, version, dateVariable);
        }
    }

    static final List<Template> ALL = load();
    static final Template EVENT_V1 = original("event");
    static final Template SURVEY_V1 = original("survey");

    private static List<Template> load() {
        try (var input = TemplateCatalog.class.getResourceAsStream("/template-catalog.json")) {
            var entries = new ObjectMapper().readValue(input, Entry[].class);
            var templates = Arrays.stream(entries).map(Entry::template).toList();
            if (templates.stream().map(Template::id).distinct().count() != templates.size()) {
                throw new IllegalArgumentException("模板编号重复");
            }
            return templates;
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static Template original(String id) {
        Template current = require(id);
        return new Template(id, current.name(), current.channel(), current.content());
    }

    static Template require(String id) {
        return ALL.stream().filter(t -> t.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("请选择有效的消息模板"));
    }
}
