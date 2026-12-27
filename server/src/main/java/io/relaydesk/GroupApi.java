package io.relaydesk;

import io.relaydesk.domain.Actor;
import io.relaydesk.domain.RecipientGroup;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/groups")
class GroupApi {
    record CreateGroup(String name, List<String> recipients) {}
    record ChangeMembers(Long version, List<String> recipients) {}

    private final GroupStore store;

    GroupApi(GroupStore store) {
        this.store = store;
    }

    @GetMapping
    ResponseEntity<List<RecipientGroup>> list() {
        var result = store.listing();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Relay-Isolated-Count", Integer.toString(result.isolatedCount()))
                .body(result.groups());
    }

    @GetMapping("/{id}")
    ResponseEntity<RecipientGroup> group(@PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.get(id));
    }

    @PostMapping
    ResponseEntity<RecipientGroup> create(@RequestBody CreateGroup request, @RequestHeader HttpHeaders headers) {
        Actor.requireAuthor(DemoIdentity.read(headers));
        var group = RecipientGroup.create(UUID.randomUUID().toString(), request.name(), request.recipients());
        var saved = store.create(group);
        return ResponseEntity.status(saved.created() ? HttpStatus.CREATED : HttpStatus.OK).body(saved.group());
    }

    @PutMapping("/{id}")
    RecipientGroup update(@PathVariable String id, @RequestBody ChangeMembers request, @RequestHeader HttpHeaders headers) {
        Actor.requireAuthor(DemoIdentity.read(headers));
        if (request.version() == null || request.version() < 1) throw invalidVersion();
        return store.update(id, request.version(), request.recipients());
    }

    @DeleteMapping("/{id}")
    RecipientGroup delete(@PathVariable String id, @RequestParam(required = false) String version,
                          @RequestHeader HttpHeaders headers) {
        Actor.requireAuthor(DemoIdentity.read(headers));
        if (version == null || !version.matches("[1-9][0-9]{0,18}")) throw invalidVersion();
        try {
            return store.delete(id, Long.parseLong(version));
        } catch (NumberFormatException invalid) {
            throw invalidVersion();
        }
    }

    private static IllegalArgumentException invalidVersion() {
        return new IllegalArgumentException("请提供正确的分组版本");
    }
}
