package io.relaydesk.domain;

public record Template(String id, String name, Channel channel, String content) {
    public Template {
        if (id == null || id.isBlank() || name == null || name.isBlank()
                || channel == null || content == null || content.isBlank()) {
            throw new IllegalArgumentException("模板信息不完整");
        }
    }
}
