package ru.spbsetu.moipis.process;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.spbsetu.moipis.config.ProcessConfiguration;
import ru.spbsetu.moipis.model.Catalog;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Replays the five rows of the variant 1 journal (ГОСТ Р 58451-2019) through the engine and checks
 * that each paper row unfolds into a reproducible chain of commands, events and measurements.
 */
class MedTechJournalTests {
    private Catalog catalog;
    private ProcessEngine engine;
    private ProcessService service;
    private final List<ProcessService.Result> log = new ArrayList<>();

    @BeforeEach
    void load() throws Exception {
        try (var input = getClass().getResourceAsStream("/medtech-tor.yaml")) {
            var configuration = ProcessConfiguration.read(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            catalog = new Catalog(configuration);
            engine = new ProcessEngine(catalog);
            log.clear();
            service = new ProcessService(engine, log::add);
        }
    }

    private ProcessService.Result send(Map<String, Object> command) {
        var result = service.send(command);
        assertTrue(log.contains(result));
        return result;
    }

    private ProcessService.Result start(String user, String object) {
        return send(Map.of("type", "start", "user", user, "object", object));
    }

    private ProcessService.Result act(String user, String object, String action) {
        return send(Map.of("type", "action", "user", user, "object", object, "action", action));
    }

    private ProcessService.Result act(String user, String object, String action,
                                      Map<String, Object> values, Map<String, Object> metadata) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("type", "action");
        command.put("user", user);
        command.put("object", object);
        command.put("action", action);
        command.put("values", values);
        command.put("metadata", metadata);
        return send(command);
    }

    private void accepted(ProcessService.Result result, String state) {
        assertEquals("accepted", result.result(), result.reason());
        assertEquals(state, result.stateAfter());
    }

    /** Reads the default model from the classpath, the same way the application does. */
    private String configurationText() {
        try (var input = getClass().getResourceAsStream("/medtech-tor.yaml")) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Starts the ventilator and both of its nodes, as the journal assumes a live object graph. */
    private void startVentilator(String device) {
        assertEquals("accepted", start("gromov", device).result());
        for (String node : List.of(catalog.object(device).linked("sensors").getFirst(),
                catalog.object(device).linked("batteries").getFirst())) {
            assertEquals("accepted", start("titov", node).result(), "start " + node);
        }
    }

    @Test
    void februaryRowOfTheJournalUnfoldsIntoOnePlannedCycle() {
        startVentilator("vent-4012");
        assertEquals("operating", engine.instance("vent-4012").state());

        // 1. The engineer starts periodic ТО-1 with the journal columns as metadata.
        var begin = act("gromov", "vent-4012", "begin_maintenance", Map.of(),
                Map.of("date", "12.02.2026", "work", "Периодическое ТО (ТО-1)"));
        accepted(begin, "maintenance");
        assertEquals("12.02.2026", begin.metadata().get("date"));
        // Both nodes were pulled into their maintenance states by an event.
        assertEquals("calibration", engine.instance("sensor-dk11").state());
        assertEquals("charging", engine.instance("battery-bp04").state());
        assertEquals(2, log.stream().filter(entry -> entry.kind().equals("event")).count());

        // 2. The metrologist calibrates the sensor and confirms the battery charge.
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");

        // 3. Signature of the executor, then acceptance by the head of the unit.
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        accepted(act("lebedeva", "vent-4012", "accept"), "operating");
        assertEquals("Периодическое ТО (ТО-1)", begin.metadata().get("work"));
    }

    @Test
    void acceptanceRequiresEveryNodeToBeServiceableAndCalibrated() {
        startVentilator("vent-4012");
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        // Sensor and battery are still in calibration/charging: acceptance must fail.
        var rejected = act("lebedeva", "vent-4012", "accept");
        assertEquals("rejected", rejected.result());
        assertEquals("inspection", rejected.stateAfter());
        assertEquals("Transition condition is false", rejected.reason());
    }

    @Test
    void visualCheckAloneIsNotEnoughForAcceptance() {
        startVentilator("vent-4012");
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        // A simple visual check returns the sensor to serviceable but leaves no calibration decision.
        accepted(act("titov", "sensor-dk11", "visual_check"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        assertEquals("rejected", act("lebedeva", "vent-4012", "accept").result());
        // The accepting representative sends the unit back, the sensor is calibrated on the stand,
        // and the next acceptance passes.
        accepted(act("lebedeva", "vent-4012", "return_for_rework"), "maintenance");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        accepted(act("lebedeva", "vent-4012", "accept"), "operating");
    }

    @Test
    void julyRowRecordsASensorFaultAndItsElimination() {
        startVentilator("vent-4087");
        // The sensor of the second device is out of tolerance: fault -> event -> device in maintenance.
        accepted(act("titov", "sensor-dk18", "report_fault"), "fault");
        assertEquals("maintenance", engine.instance("vent-4087").state());

        accepted(act("titov", "sensor-dk18", "take_for_calibration"), "calibration");
        // The replacement cell is recorded as a measurement change 6.4 -> 1.1, the unit stays in calibration.
        var replaced = act("titov", "sensor-dk18", "replace_cell",
                Map.of("accuracy", 1.1), Map.of("note", "Замена ячейки ДК-18"));
        accepted(replaced, "calibration");
        assertEquals("accuracy", replaced.changes().getFirst().parameter());
        assertEquals(6.4, ((Number) replaced.changes().getFirst().before()).doubleValue());
        assertEquals(1.1, ((Number) replaced.changes().getFirst().after()).doubleValue());

        accepted(act("titov", "sensor-dk18", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp08", "confirm_charge"), "serviceable");
        accepted(act("titov", "vent-4087", "works_completed"), "inspection");
        accepted(act("sokolova", "vent-4087", "accept"), "operating");
    }

    @Test
    void offToleranceMeasurementIsRecordedAndThenBlocksAcceptance() {
        startVentilator("vent-4087");
        // The cell is replaced but the recorded accuracy is still 6.4 %, above 3,0 %.
        accepted(act("titov", "sensor-dk18", "report_fault"), "fault");
        accepted(act("titov", "sensor-dk18", "take_for_calibration"), "calibration");
        var measured = act("titov", "sensor-dk18", "replace_cell", Map.of("accuracy", 6.4), Map.of());
        accepted(measured, "calibration");
        // The stand calibration is refused: the measurement is outside the tolerance.
        assertEquals("rejected", act("titov", "sensor-dk18", "calibrate").result());
        assertEquals("calibration", engine.instance("sensor-dk18").state());
        // A correct measurement unblocks the step.
        accepted(act("titov", "sensor-dk18", "replace_cell", Map.of("accuracy", 1.1), Map.of()),
                "calibration");
        accepted(act("titov", "sensor-dk18", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp08", "confirm_charge"), "serviceable");
        accepted(act("titov", "vent-4087", "works_completed"), "inspection");
        accepted(act("sokolova", "vent-4087", "accept"), "operating");
    }

    @Test
    void inspectorReturnSendsBothNodesBackForRecheck() {
        startVentilator("vent-4012");
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");

        var returned = act("lebedeva", "vent-4012", "return_for_rework", Map.of(),
                Map.of("remark", "Не подтверждена калибровка ДК-11"));
        accepted(returned, "maintenance");
        assertEquals("Не подтверждена калибровка ДК-11", returned.metadata().get("remark"));
        assertEquals("calibration", engine.instance("sensor-dk11").state());
        assertEquals("charging", engine.instance("battery-bp04").state());

        // Second pass succeeds only after both nodes are re-confirmed.
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        accepted(act("lebedeva", "vent-4012", "accept"), "operating");
    }

    @Test
    void batteryDefectIsEliminatedByReplacingTheModule() {
        startVentilator("vent-5108");
        // The block reports the defect itself: the event pulls the device from operating into ТОиР.
        accepted(act("titov", "battery-bp19", "report_fault"), "fault");
        assertEquals("maintenance", engine.instance("vent-5108").state());
        accepted(act("titov", "battery-bp19", "take_for_charge"), "charging");
        // 58 % is below the tolerance, so confirming the old charge is impossible.
        assertEquals("rejected", act("titov", "battery-bp19", "confirm_charge").result());
        // Replacing the module normalises the measurement declaratively (set: capacity 96).
        var replaced = act("titov", "battery-bp19", "replace_module");
        accepted(replaced, "serviceable");
        assertEquals("capacity", replaced.changes().getFirst().parameter());
        assertEquals(58, ((Number) replaced.changes().getFirst().before()).intValue());
        assertEquals(96, ((Number) replaced.changes().getFirst().after()).intValue());

        accepted(act("titov", "sensor-dk25", "calibrate"), "serviceable");
        accepted(act("gromov", "vent-5108", "works_completed"), "inspection");
        accepted(act("karpov", "vent-5108", "accept"), "operating");
    }

    @Test
    void portableToleranceIsWiderThanTheStationaryOne() {
        assertEquals(0, catalog.parameter("stationary_ventilator", "volume_deviation").max().intValue() - 10);
        assertEquals(0, catalog.parameter("portable_ventilator", "volume_deviation").max().intValue() - 15);

        // 12.4 % fails the stationary tolerance but stays inside the portable one.
        startVentilator("vent-4012");
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        var deviated = act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 12.4), Map.of());
        accepted(deviated, "maintenance");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        assertEquals("rejected", act("lebedeva", "vent-4012", "accept").result());

        startVentilator("vent-5108");
        accepted(act("gromov", "vent-5108", "begin_maintenance"), "maintenance");
        accepted(act("gromov", "vent-5108", "adjust_device", Map.of("volume_deviation", 12.4), Map.of()),
                "maintenance");
        accepted(act("titov", "sensor-dk25", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp19", "replace_module"), "serviceable");
        accepted(act("gromov", "vent-5108", "works_completed"), "inspection");
        accepted(act("karpov", "vent-5108", "accept"), "operating");
    }

    @Test
    void plannedAndUnplannedWorkAreDifferentRolesInTheSameState() {
        startVentilator("vent-4012");
        // The engineer may not file the unit's own repair request; the accepting representative may.
        assertEquals("rejected", act("gromov", "vent-4012", "request_repair").result());
        accepted(act("lebedeva", "vent-4012", "request_repair"), "maintenance");
        assertEquals("calibration", engine.instance("sensor-dk11").state());
    }

    @Test
    void acceptanceNeedsPassportDataAndAFullComposition() {
        startVentilator("vent-4012");
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        // The sensor is now calibrated, but the device deviation moved out of tolerance.
        accepted(act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 10.5), Map.of()),
                "inspection");
        assertEquals("rejected", act("lebedeva", "vent-4012", "accept").result());
        accepted(act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 3.8), Map.of()),
                "inspection");
        accepted(act("lebedeva", "vent-4012", "accept"), "operating");
    }

    @Test
    void aNodeMayOnlyBeStartedByTheMetrologist() {
        startVentilator("vent-4012");
        assertEquals("rejected", start("gromov", "sensor-dk11").result());
        assertEquals("rejected", act("gromov", "sensor-dk11", "calibrate").result());
    }

    @Test
    void bothVentilatorSubtypesShareOneInheritedTemplateThatTheUiCanResolve() {
        // The GUI must list subclass objects whose template lives on the base class. The API gives it
        // the object class and the whole model, so the same lookup as the engine must resolve them.
        assertEquals("ventilator_service", catalog.template("stationary_ventilator").process());
        assertEquals("ventilator_service", catalog.template("portable_ventilator").process());
        assertNotEquals("stationary_ventilator", catalog.template("stationary_ventilator").classId());
        assertEquals(3, catalog.objects().stream()
                .filter(object -> catalog.template(object.classId()) != null)
                .filter(object -> object.classId().endsWith("ventilator"))
                .count());
        // Without `inherit` the subclasses would have no template at all, and the UI would hide them.
        assertNull(new Catalog(ProcessConfiguration.read(configurationText()
                        .replace("inherit: true", "inherit: false")))
                .template("stationary_ventilator"));
    }

    @Test
    void repeatedCyclesOfTheSameUnitAreAppendedToTheSameJournal(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("medtech.jsonl");
        try (var audit = new AuditLog.JsonLines(file)) {
            service = new ProcessService(engine, audit);
            service.send(Map.of("type", "start", "user", "gromov", "object", "vent-4012"));
            service.send(Map.of("type", "start", "user", "titov", "object", "sensor-dk11"));
            service.send(Map.of("type", "start", "user", "titov", "object", "battery-bp04"));
            for (int cycle = 1; cycle <= 2; cycle++) {
                var begin = new LinkedHashMap<String, Object>();
                begin.put("type", "action");
                begin.put("user", "gromov");
                begin.put("object", "vent-4012");
                begin.put("action", "begin_maintenance");
                begin.put("metadata", Map.of("cycle", cycle, "work", "Периодическое ТО"));
                service.send(begin);
                service.send(Map.of("type", "action", "user", "titov", "object", "sensor-dk11",
                        "action", "calibrate"));
                service.send(Map.of("type", "action", "user", "titov", "object", "battery-bp04",
                        "action", "confirm_charge"));
                service.send(Map.of("type", "action", "user", "gromov", "object", "vent-4012",
                        "action", "works_completed"));
                service.send(Map.of("type", "action", "user", "lebedeva", "object", "vent-4012",
                        "action", "accept", "metadata", Map.of("cycle", cycle, "launch", "дата пуска")));
            }
        }
        var mapper = JsonMapper.builder().build();
        List<JsonNode> entries = Files.readAllLines(file).stream().map(mapper::readTree).toList();
        var accepted = entries.stream()
                .filter(entry -> "accepted".equals(entry.get("result").asString()))
                .filter(entry -> "inspection".equals(entry.path("state_before").asString()))
                .filter(entry -> "operating".equals(entry.path("state_after").asString()))
                .toList();
        // Two full cycles return the same unit to `operating` twice from `inspection`.
        assertEquals(2, accepted.size());
        assertEquals(List.of(1, 2), accepted.stream()
                .map(entry -> entry.get("metadata").get("cycle").asInt()).toList());
    }

    @Test
    void journalScenarioIsIndependentOfClassNamesInTheEngine() throws Exception {
        // The execution core (model + process packages) contains no variant-specific identifiers.
        // config/ProcessConfiguration only names the default model file and is configuration, not logic.
        List<String> domainWords = List.of("ventilator", "oxygen_sensor", "battery", "medtech",
                "volume_deviation", "accuracy", "capacity", "metrologist", "inspector");
        for (String packageName : List.of("model", "process")) {
            Path directory = Path.of("src/main/java/ru/spbsetu/moipis", packageName);
            try (var files = Files.walk(directory)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    String source = Files.readString(file, StandardCharsets.UTF_8).toLowerCase();
                    for (String domainWord : domainWords) {
                        assertFalse(source.contains(domainWord),
                                file + " must stay domain-neutral but contains " + domainWord);
                    }
                }
            }
        }
    }
}
