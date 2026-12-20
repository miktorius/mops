package ru.spbsetu.moipis.process;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.spbsetu.moipis.config.ProcessConfiguration;
import ru.spbsetu.moipis.model.Catalog;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MaintenanceTests {
    private String yaml;
    private Catalog catalog;
    private ProcessEngine engine;
    private ProcessService service;
    private final List<ProcessService.Result> log = new ArrayList<>();

    @BeforeEach
    void setup() throws IOException {
        yaml = Files.readString(Path.of("examples/medtech.yaml"));
        configure(yaml);
    }

    private void configure(String model) {
        catalog = new Catalog(ProcessConfiguration.read(model));
        engine = new ProcessEngine(catalog);
        service = new ProcessService(engine, log::add);
    }

    private void start(String... ids) {
        for (String id : ids) {
            assertEquals("accepted", service.send(Map.of("type", "start", "user", "gromov", "object", id)).result());
        }
    }

    private ProcessService.Result act(String user, String id, String action) {
        return service.send(Map.of("type", "action", "user", user, "object", id, "action", action));
    }

    private ProcessService.Result write(String id, String action, Object value) {
        return service.send(Map.of("type", "action", "user", "gromov", "object", id, "action", action, "value", value));
    }

    private void checkNodes(String sensor, String battery, String sensorAction) {
        assertEquals("accepted", write(sensor, "measure", 3).result());
        assertEquals("accepted", act("gromov", sensor, sensorAction).result());
        assertEquals("accepted", write(battery, "measure", 80).result());
        assertEquals("accepted", act("gromov", battery, "test").result());
    }

    @Test
    void sameTemplateUsesLimitsOfActualSubclassAndKeepsInstancesSeparate() {
        assertSame(catalog.template("ventilator"), catalog.template("stationary"));
        assertSame(catalog.template("stationary"), catalog.template("portable"));
        start("ИВЛ-4012", "ДК-11", "БП-04", "ИВЛ-5108", "ДК-25", "БП-19");
        assertEquals("accepted", write("ИВЛ-4012", "begin", 12.4).result());
        assertEquals("ready", engine.instance("ДК-25").state());
        assertEquals("accepted", write("ИВЛ-5108", "begin", 12.4).result());
        checkNodes("ДК-11", "БП-04", "test");
        checkNodes("ДК-25", "БП-19", "test");
        assertEquals("rejected", act("gromov", "ИВЛ-4012", "sign").result());
        assertEquals("review", act("gromov", "ИВЛ-5108", "sign").stateAfter());
        assertEquals("accepted", write("ИВЛ-4012", "adjust", 10).result());
        assertEquals("review", act("gromov", "ИВЛ-4012", "sign").stateAfter());
    }

    @Test
    void exactTemplateWinsAndInheritanceRequiresExplicitOptIn() {
        configure(yaml.replace("include_subclasses: true", "include_subclasses: false"));
        assertNull(catalog.template("stationary"));
        configure(yaml + """

                  - process: custom
                    class: stationary
                    states: [{id: active, initial: true}]
                """);
        assertEquals("custom", catalog.template("stationary").process());
        assertEquals("maintenance", catalog.template("portable").process());
    }

    @Test
    void failedStartOfCycleDoesNotWriteOrEmit() {
        start("ИВЛ-4012", "ДК-11");
        var before = engine.instance("ИВЛ-4012");
        var result = write("ИВЛ-4012", "begin", 4);
        assertEquals("rejected", result.result());
        assertNull(result.change());
        assertNull(catalog.object("ИВЛ-4012").values().get("deviation"));
        assertEquals(before, engine.instance("ИВЛ-4012"));
        assertEquals(3, log.size());
    }

    @Test
    void missingRecipientDoesNotCommitMeasurementOrFirstEmission() {
        configure(yaml.replace("event: check, to: battery", "event: check, to: missing"));
        start("ИВЛ-4012", "ДК-11", "БП-04");
        assertEquals("rejected", write("ИВЛ-4012", "begin", 4).result());
        assertNull(catalog.object("ИВЛ-4012").values().get("deviation"));
        assertEquals("ready", engine.instance("ДК-11").state());
        assertEquals(4, log.size());
    }

    @Test
    void acceptsBadReadingButBlocksApprovalUntilSuccessfulRetest() {
        start("ИВЛ-4012", "ДК-11", "БП-04");
        write("ИВЛ-4012", "begin", 5);
        var reading = write("БП-04", "measure", 58);
        assertEquals(new BigDecimal("58"), reading.change().after());
        assertEquals("rejected", act("gromov", "БП-04", "test").result());
        assertEquals("measure", engine.instance("БП-04").lastAction());
        var report = act("gromov", "БП-04", "report");
        assertEquals(report.id(), log.getLast().parentId());
        assertEquals("repair", engine.instance("ИВЛ-4012").state());
        assertEquals("rejected", act("gromov", "ИВЛ-4012", "recheck").result());
        assertEquals(reading.change().after(), write("БП-04", "replace", 96).change().before());
        assertEquals("ready", act("gromov", "БП-04", "test").stateAfter());
        assertEquals("rejected", act("gromov", "ИВЛ-4012", "recheck").result());
        write("ДК-11", "measure", 1.2);
        act("gromov", "ДК-11", "test");
        assertEquals("service", act("gromov", "ИВЛ-4012", "recheck").stateAfter());
    }

    @Test
    void inspectionAloneCannotReplaceTestAndOnlyClinicCanAccept() {
        start("ИВЛ-4012", "ДК-11", "БП-04");
        write("ИВЛ-4012", "begin", 4.2);
        checkNodes("ДК-11", "БП-04", "inspect");
        assertEquals("rejected", act("lebedeva", "ИВЛ-4012", "sign").result());
        assertEquals("review", act("gromov", "ИВЛ-4012", "sign").stateAfter());
        assertEquals("rejected", act("lebedeva", "ИВЛ-4012", "accept").result());
        assertEquals("service", act("lebedeva", "ИВЛ-4012", "return").stateAfter());
        checkNodes("ДК-11", "БП-04", "test");
        act("gromov", "ИВЛ-4012", "sign");
        assertEquals("rejected", act("gromov", "ИВЛ-4012", "accept").result());
        assertEquals("operating", act("lebedeva", "ИВЛ-4012", "accept").stateAfter());
    }

    @Test
    void validatesMeasurementTypeMetadataAndActionBeforeMutation() {
        start("ИВЛ-4012", "ДК-11", "БП-04");
        assertEquals("error", act("gromov", "ИВЛ-4012", "begin").result());
        assertEquals("error", write("ИВЛ-4012", "begin", "4.2").result());
        assertEquals("error", service.sendJson("""
                {"type":"action","user":"gromov","object":"ИВЛ-4012","action":"begin","value":4.2,"metadata":[]}
                """).result());
        assertEquals("rejected", service.sendJson("""
                {"type":"action","user":"lebedeva","object":"ИВЛ-4012","action":"begin","value":4.2}
                """).result());
        assertNull(catalog.object("ИВЛ-4012").values().get("deviation"));
        write("ИВЛ-4012", "begin", 4.2);
        assertEquals("error", write("БП-04", "measure", 89.5).result());
        assertEquals("error", write("БП-04", "test", 90).result());
        assertEquals("checking", engine.instance("БП-04").state());
        assertNull(catalog.object("БП-04").values().get("capacity"));
        assertEquals("rejected", write("ИВЛ-4012", "adjust", 6).result());
        assertEquals(new BigDecimal("4.2"), catalog.object("ИВЛ-4012").values().get("deviation"));
    }

    @Test
    void rejectsUnknownOrNonNumericWriteTargets() {
        for (String field : List.of("unknown", "model", "sensor")) {
            assertThrows(IllegalArgumentException.class, () -> configure(yaml.replace("write: deviation", "write: " + field)));
        }
    }

    @Test
    void ownedMembershipIsTypedUniqueAndSuppliesBothLinks() {
        assertEquals(List.of("ДК-11"), catalog.object("ИВЛ-4012").linked("sensor"));
        assertEquals(List.of("ИВЛ-4012"), catalog.object("ДК-11").linked("owner"));
        for (String invalid : List.of("[ДК-11]", "[ДК-18, ДК-18]", "[БП-04]", "[unknown]", "ДК-18")) {
            assertThrows(IllegalArgumentException.class, () -> configure(yaml.replace("[ДК-18]", invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> configure(yaml.replace("id: ДК-11, class:",
                "id: ДК-11, links: {owner: [ИВЛ-4087]}, class:")));
    }

    @Test
    void rejectsOwnershipCyclesIncludingSelfReferences() {
        String model = """
                classes:
                  - id: assembly
                    parameters: [{id: parts, type: assembly, owned: true}]
                objects:
                  - {id: a, class: assembly, values: {parts: [b]}}
                  - {id: b, class: assembly, values: {parts: [a]}}
                """;
        assertThrows(IllegalArgumentException.class, () -> configure(model));
        assertThrows(IllegalArgumentException.class, () -> configure(model.replace("[b]", "[]").replace("[a]", "[b]")));
    }
}
