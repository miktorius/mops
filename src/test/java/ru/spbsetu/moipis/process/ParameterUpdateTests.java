package ru.spbsetu.moipis.process;

import org.junit.jupiter.api.Test;
import ru.spbsetu.moipis.config.ProcessConfiguration;
import ru.spbsetu.moipis.model.Catalog;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ParameterUpdateTests {
    private static final String MODEL = """
            classes:
              - id: item
                parameters:
                  - {id: label, type: string, writable: true, default: old}
                  - {id: count, type: integer, writable: true, min: 1, max: 10, default: 0}
            objects: [{id: book, class: item}]
            roles: [{id: editor}, {id: reader}]
            users:
              - {id: alice, roles: [editor]}
              - {id: bob, roles: [reader]}
            processes:
              - process: inventory
                class: item
                create_roles: [editor]
                update_roles: [editor]
                states: [{id: active, initial: true, roles: [editor, reader]}]
                actions:
                  - {id: rename, write: label}
                  - {id: restock, write: count}
                  - {id: reset}
                predicates: [{id: enough, parameter: count, operator: in_range}]
                transitions:
                  - {from: active, action: rename, to: active}
                  - {from: active, action: reset, to: active, set: {count: 0}}
                  - from: active
                    action: restock
                    to: active
                    condition: [[not enough]]
                    set: {label: stocked}
                    after_condition: [[enough]]
            """;

    private Catalog catalog;
    private ProcessService service;

    private void start(String model) {
        catalog = new Catalog(ProcessConfiguration.read(model));
        service = new ProcessService(new ProcessEngine(catalog), entry -> {});
        assertEquals("accepted", service.send(Map.of("type", "start", "user", "alice", "object", "book")).result());
    }

    private ProcessService.Result input(String action, Object value) {
        return service.send(Map.of("type", "action", "object", "book", "user", "alice", "action", action, "value", value));
    }

    @Test
    void stringShorthandAndUnchangedValues() {
        start(MODEL);
        assertEquals("new", input("rename", "new").change().after());
        var same = input("rename", "new");
        assertEquals("accepted", same.result());
        assertTrue(same.changes().isEmpty());
        assertNull(same.change());
        assertEquals("error", input("rename", 42).result());
    }

    @Test
    void checksOldAndProposedValuesAndRollsBackBothFields() {
        start(MODEL);
        var original = catalog.object("book");
        assertEquals("rejected", input("restock", 15).result());
        assertSame(original, catalog.object("book"));
        assertEquals(2, input("restock", 4).changes().size());
        assertEquals("rejected", input("restock", 5).result());
        assertEquals("stocked", catalog.object("book").values().get("label"));
        assertEquals("4", catalog.object("book").values().get("count").toString());
    }

    @Test
    void ambiguousCandidatesNeverCommitTheirStagedValues() {
        start(MODEL + """
                      - {from: active, action: restock, to: active, set: {label: alternative}}
                """);
        var original = catalog.object("book");
        var result = input("restock", 4);
        assertEquals("error", result.result());
        assertTrue(result.reason().contains("Ambiguous"));
        assertSame(original, catalog.object("book"));
        assertEquals(2, input("restock", 15).changes().size());
        assertEquals("alternative", catalog.object("book").values().get("label"));
    }

    @Test
    void automaticAssignmentRequiresPermissionAndCannotBeOverriddenByClient() {
        start(MODEL);
        input("restock", 4);
        var before = catalog.object("book");
        assertEquals("error", service.sendJson("""
                {"type":"action","user":"alice","object":"book","action":"reset","values":{"count":5}}
                """).result());
        var denied = service.sendJson("""
                {"type":"action","user":"bob","object":"book","action":"reset","metadata":{"note":"attempt"}}
                """);
        assertEquals("rejected", denied.result());
        assertEquals(Map.of("note", "attempt"), ((Map<?, ?>) denied.command()).get("metadata"));
        assertSame(before, catalog.object("book"));
        var result = service.sendJson("""
                {"type":"action","user":"alice","object":"book","action":"reset"}
                """);
        assertEquals("0", result.change().after().toString());
    }

    @Test
    void legacyNumericWriteStillWorksButCannotBypassExplicitReadOnly() {
        String legacy = MODEL.replace("update_roles: [editor]", "")
                .replace("type: integer, writable: true", "type: integer")
                .replace(", set: {count: 0}", "");
        start(legacy);
        assertEquals("accepted", input("restock", 3).result());
        assertThrows(IllegalArgumentException.class, () -> start(legacy.replace("type: integer", "type: integer, writable: false")));
        assertThrows(IllegalArgumentException.class, () -> start(MODEL.replace("type: integer, writable: true", "type: integer")));
    }
}
