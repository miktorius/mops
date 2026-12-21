package ru.spbsetu.moipis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MaintenanceScenarioTests {
    @Test
    void replaysFiveRecordsAndAuditsTheTwoSignaturesAndRepairs(@TempDir Path directory) throws IOException {
        MopsApplication.replay(Path.of("examples/medtech.yaml"), Path.of("examples/medtech.jsonl"), directory);
        Path file;
        try (var logs = Files.list(directory)) {
            file = logs.findFirst().orElseThrow();
        }
        var mapper = JsonMapper.builder().build();
        var entries = Files.readAllLines(file).stream().map(mapper::readTree).toList();
        assertEquals(67, entries.size());
        var commands = new HashMap<String, JsonNode>();
        var states = new HashMap<String, String>();
        for (var entry : entries) {
            assertEquals("accepted", entry.get("result").asString());
            assertTrue(entry.get("changes").isArray());
            String object = entry.get("object").asString();
            String previous = states.put(object, entry.get("state_after").asString());
            if (previous == null) {
                assertTrue(entry.get("state_before").isNull());
                assertEquals("start", entry.at("/command/type").asString());
            } else {
                assertEquals(previous, entry.get("state_before").asString());
            }
            if (entry.get("kind").asString().equals("command")) {
                commands.put(entry.get("id").asString(), entry);
            } else {
                assertTrue(entry.get("command").isNull());
                var cause = commands.get(entry.get("parent_id").asString());
                assertNotNull(cause);
                assertEquals(cause.get("object"), entry.at("/event/source"));
                assertEquals(object, entry.at("/event/recipient").asString());
                boolean defect = entry.at("/event/event").asString().equals("defect");
                assertEquals(defect ? "report" : "begin", cause.at("/command/action").asString());
                assertEquals(defect ? "repair" : "checking", states.get(object));
            }
        }
        assertEquals(54, commands.size());
        assertEquals(9, states.size());
        assertEquals(3, states.values().stream().filter("operating"::equals).count());
        assertEquals(6, states.values().stream().filter("ready"::equals).count());

        var starts = actions(entries, "begin");
        var signs = actions(entries, "sign");
        var approvals = actions(entries, "accept");
        assertEquals(List.of("ИВЛ-4012", "ИВЛ-5108", "ИВЛ-4087", "ИВЛ-4012", "ИВЛ-5108"),
                approvals.stream().map(row -> row.get("object").asString()).toList());
        assertEquals(List.of("2026-02-12", "2026-05-04", "2026-07-19", "2026-09-14", "2026-11-03"),
                approvals.stream().map(row -> row.at("/command/metadata/date").asString()).toList());
        assertEquals(List.of("gromov", "gromov", "titov", "gromov", "titov"),
                signs.stream().map(row -> row.get("user").asString()).toList());
        assertEquals(List.of("lebedeva", "karpov", "sokolova", "lebedeva", "karpov"),
                approvals.stream().map(row -> row.get("user").asString()).toList());
        for (int i = 0; i < 5; i++) {
            assertEquals(starts.get(i).get("object"), signs.get(i).get("object"));
            assertEquals(signs.get(i).get("object"), approvals.get(i).get("object"));
            assertTrue(starts.get(i).at("/command/metadata/kind").isString());
            assertTrue(signs.get(i).at("/command/metadata/work").isString());
            assertTrue(signs.get(i).at("/command/metadata/parts").isString());
            assertTrue(approvals.get(i).at("/command/metadata/decision").isString());
        }

        assertChange(actions(entries, "replace").getFirst(), "БП-19", "capacity", 58, 96);
        assertChange(actions(entries, "calibrate").getFirst(), "ДК-18", "error", 6.4, 1.1);
        assertChange(actions(entries, "calibrate").getLast(), "ДК-11", "error", 4.8, 1.4);
        assertChange(starts.get(3), "ИВЛ-4012", "deviation", 4.2, 12.4);
        assertChange(actions(entries, "adjust").getFirst(), "ИВЛ-4012", "deviation", 12.4, 3.8);
        assertChange(actions(entries, "measure").getLast(), "БП-19", "capacity", 96, 91);
    }

    private List<JsonNode> actions(List<JsonNode> log, String name) {
        return log.stream().filter(entry -> name.equals(entry.at("/command/action").asString(""))).toList();
    }

    private void assertChange(JsonNode entry, String object, String parameter, double before, double after) {
        assertEquals(object, entry.get("object").asString());
        assertEquals(1, entry.get("changes").size());
        assertEquals(entry.at("/changes/0"), entry.get("change"));
        assertEquals(parameter, entry.at("/change/parameter").asString());
        assertEquals(before, entry.at("/change/before").asDouble());
        assertEquals(after, entry.at("/change/after").asDouble());
    }
}
