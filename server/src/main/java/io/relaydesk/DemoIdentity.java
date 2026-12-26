package io.relaydesk;

import io.relaydesk.domain.Actor;
import java.util.List;
import org.springframework.http.HttpHeaders;

/** The caller chooses one predefined persona, never a set of permissions. This is not authentication. */
final class DemoIdentity {
    private DemoIdentity() {}

    static Actor read(HttpHeaders headers) {
        List<String> values = headers.get("X-Relay-Actor");
        if (values == null || values.size() != 1) {
            throw new Actor.Forbidden("请使用 X-Relay-Actor 指定一个演示身份");
        }
        return switch (values.get(0)) {
            case "AUTHOR" -> Actor.AUTHOR;
            case "REVIEWER" -> Actor.REVIEWER;
            case "VERIFIER" -> Actor.VERIFIER;
            case "ADMIN" -> Actor.ADMIN;
            default -> throw new Actor.Forbidden("无效的演示身份");
        };
    }
}
