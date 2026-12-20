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
 * Reproduces the five rows of the variant 1 journal (ГОСТ Р 58451-2019, приложение Б) in
 * chronological order on one engine instance, without recreating it between rows, and checks the
 * real JSONL file produced by the run.
 *
 * <p>Unlike {@link MedTechJournalTests}, which isolates individual mechanisms, this class is the
 * end-to-end acceptance test for the journal: the same units are serviced twice, nodes report
 * defects, measurements move as the paper blank says, and every column of the blank ends up either
 * in an object, in a transition or in the command metadata of the log.</p>
 */
class JournalReplayTests {
    private static final String DATE = "date";
    private static final String WORK = "work";
    private static final String PARTS = "parts";
    private static final String DECISION = "decision";
    private static final String PERFORMER = "performer";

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

    // --- the whole journal ---------------------------------------------------

    @Test
    void allFiveRowsAreReplayedInChronologicalOrderIntoOneJsonlFile(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("journal.jsonl");
        try (var audit = new AuditLog.JsonLines(file)) {
            // Record every step both in memory and in the real audit file.
            service = new ProcessService(engine, result -> {
                log.add(result);
                audit.write(result);
            });
            replayTheWholeJournal();
        }

        List<JsonNode> entries = Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .map(JsonMapper.builder().build()::readTree)
                .toList();
        assertFalse(entries.isEmpty());
        assertEquals(log.size(), entries.size(), "every audited step is one JSONL line");
        assertTrue(entries.stream().allMatch(entry -> "accepted".equals(entry.get("result").asString())
                        || "rejected".equals(entry.get("result").asString())),
                "the journal run contains no engine errors");

        // Three units are serviced twice or more, so cycles repeat on the same objects.
        assertEquals(2, countAccepted(entries, "vent-4012", "inspection", "operating"));
        assertEquals(2, countAccepted(entries, "vent-5108", "inspection", "operating"));
        assertEquals(1, countAccepted(entries, "vent-4087", "inspection", "operating"));

        // Dates and work types are journal columns, never object fields: they live in metadata and
        // every journal row appears in the log in chronological order.
        List<String> dates = entries.stream()
                .filter(entry -> entry.hasNonNull("metadata"))
                .map(entry -> entry.get("metadata").path(DATE).asString(""))
                .filter(date -> !date.isBlank())
                .distinct()
                .toList();
        assertEquals(List.of("12.02.2026", "04.05.2026", "19.07.2026", "14.09.2026", "03.11.2026"), dates);

        // Measurement changes are recorded as before -> after, exactly in journal order. Steps that
        // re-record an unchanged value produce no `changes` entry at all.
        assertEquals(List.of("capacity:58->96", "accuracy:6.4->1.1",
                        "volume_deviation:4.2->12.4", "accuracy:1.2->4.8", "accuracy:4.8->1.4",
                        "volume_deviation:12.4->3.8", "capacity:92->88",
                        "volume_deviation:8.5->7.0", "accuracy:1.8->1.5", "capacity:96->91"),
                changes(entries));

        // Deliveries carry no metadata and point to the command that caused them.
        for (JsonNode entry : entries) {
            if ("event".equals(entry.get("kind").asString())) {
                assertTrue(entry.get("metadata") == null || entry.get("metadata").isNull());
                assertFalse(entry.get("parent_id").isNull());
            }
        }

        // Every command records the user whose signature it is.
        assertTrue(entries.stream().filter(entry -> "command".equals(entry.get("kind").asString()))
                .allMatch(entry -> entry.hasNonNull("user")));

        // The defective values stay in the journal as refusals, not as silent rewrites.
        assertEquals(List.of("battery-bp19", "sensor-dk18", "vent-4012", "sensor-dk11"),
                entries.stream()
                        .filter(entry -> "rejected".equals(entry.get("result").asString()))
                        .filter(entry -> "command".equals(entry.get("kind").asString()))
                        .map(entry -> entry.get("object").asString())
                        .toList());
    }

    /** Runs rows 1–5 exactly as the paper blank describes, on one engine instance. */
    private void replayTheWholeJournal() {
        // --- Раздел 1: все три изделия и их узлы запускаются один раз на весь журнал.
        accepted(start("gromov", "vent-4012"), "operating");
        accepted(start("titov", "sensor-dk11"), "serviceable");
        accepted(start("titov", "battery-bp04"), "serviceable");
        accepted(start("titov", "vent-4087"), "operating");
        accepted(start("titov", "sensor-dk18"), "serviceable");
        accepted(start("titov", "battery-bp08"), "serviceable");
        accepted(start("gromov", "vent-5108"), "operating");
        accepted(start("titov", "sensor-dk25"), "serviceable");
        accepted(start("titov", "battery-bp19"), "serviceable");

        february();
        may();
        july();
        september();
        november();
    }

    /** 12.02.2026, ИВЛ-4012, ТО-1: дефектов нет, обе подписи, фильтр. */
    private void february() {
        accepted(act("gromov", "vent-4012", "begin_maintenance", Map.of(),
                Map.of(DATE, "12.02.2026", WORK, "Периодическое ТО (ТО-1)")), "maintenance");
        accepted(act("titov", "sensor-dk11", "record_measurement", Map.of("accuracy", 1.2),
                Map.of(DATE, "12.02.2026", WORK, "Проверка датчика ДК-11")), "calibration");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "record_measurement", Map.of("capacity", 92),
                Map.of(DATE, "12.02.2026", WORK, "Тест АКБ БП-04")), "charging");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed", Map.of(),
                Map.of(PERFORMER, "Громов Д. А., инженер по медтехнике",
                        PARTS, "Фильтр бактериальный — 1 шт.")), "inspection");
        accepted(act("lebedeva", "vent-4012", "accept", Map.of(),
                Map.of(DECISION, "Изделие исправно, допущено к эксплуатации",
                        "accepted_by", "Лебедева М. С., зав. ОРИТ № 1")), "operating");
    }

    /** 04.05.2026, ИВЛ-5108, контроль состояния: дефект АКБ БП-19, замена модуля. */
    private void may() {
        accepted(act("gromov", "vent-5108", "begin_maintenance", Map.of(),
                Map.of(DATE, "04.05.2026", WORK, "Контроль технического состояния")), "maintenance");
        // 58 % is measured on the node and reported as a defect: the event reaches the owner.
        accepted(act("titov", "battery-bp19", "record_measurement", Map.of("capacity", 58),
                Map.of(DATE, "04.05.2026", WORK, "Контроль ёмкости АКБ БП-19")), "charging");
        accepted(act("titov", "battery-bp19", "report_fault", Map.of(),
                Map.of("remark", "Падение ёмкости АКБ БП-19 до 58 % при норме ≥ 80 %")), "fault");
        assertEquals("maintenance", engine.instance("vent-5108").state());
        accepted(act("titov", "battery-bp19", "take_for_charge"), "charging");
        rejected(act("titov", "battery-bp19", "confirm_charge"), "Transition condition is false");
        accepted(act("titov", "battery-bp19", "replace_module", Map.of(),
                Map.of(PARTS, "Аккумуляторный модуль БП-19 — 1 шт.")), "serviceable");
        assertEquals(96, ((Number) catalog.object("battery-bp19").values().get("capacity")).intValue());
        accepted(act("titov", "sensor-dk25", "record_measurement", Map.of("accuracy", 1.8),
                Map.of(DATE, "04.05.2026")), "calibration");
        accepted(act("titov", "sensor-dk25", "calibrate"), "serviceable");
        accepted(act("gromov", "vent-5108", "works_completed", Map.of(),
                Map.of(PERFORMER, "Громов Д. А., инженер по медтехнике")), "inspection");
        accepted(act("karpov", "vent-5108", "accept", Map.of(),
                Map.of(DECISION, "Дефект АКБ устранён, автономная работа в норме, допущен к эксплуатации",
                        "accepted_by", "Карпов В. Н., ст. фельдшер СМП")), "operating");
    }

    /** 19.07.2026, ИВЛ-4087, ТО-2: дефект датчика ДК-18, замена ячейки и калибровка. */
    private void july() {
        // Титов — сервисный инженер: в июле и ноябре он сам подписывает работы.
        accepted(act("titov", "vent-4087", "begin_maintenance", Map.of(),
                Map.of(DATE, "19.07.2026", WORK, "Периодическое ТО (ТО-2)")), "maintenance");
        accepted(act("titov", "sensor-dk18", "record_measurement", Map.of("accuracy", 6.4),
                Map.of(DATE, "19.07.2026", WORK, "Проверка датчика ДК-18")), "calibration");
        accepted(act("titov", "sensor-dk18", "report_fault", Map.of(),
                Map.of("remark", "Погрешность ДК-18 6,4 % выше нормы 3,0 %")), "fault");
        accepted(act("titov", "sensor-dk18", "take_for_calibration"), "calibration");
        // The stand calibration is impossible while the recorded accuracy is out of tolerance.
        rejected(act("titov", "sensor-dk18", "calibrate"), "Transition condition is false");
        accepted(act("titov", "sensor-dk18", "replace_cell", Map.of("accuracy", 1.1),
                Map.of(PARTS, "Электрохимическая ячейка ДК-18 — 1 шт.")), "calibration");
        accepted(act("titov", "sensor-dk18", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp08", "record_measurement", Map.of("capacity", 89),
                Map.of(DATE, "19.07.2026")), "charging");
        accepted(act("titov", "battery-bp08", "confirm_charge"), "serviceable");
        accepted(act("titov", "vent-4087", "works_completed", Map.of(),
                Map.of(PERFORMER, "Титов Р. О., сервисный инженер")), "inspection");
        accepted(act("sokolova", "vent-4087", "accept", Map.of(),
                Map.of(DECISION, "После калибровки датчика аппарат работоспособен, допущен к эксплуатации",
                        "accepted_by", "Соколова Н. П., зав. ОРИТ № 2")), "operating");
    }

    /** 14.09.2026, ИВЛ-4012, внеплановый текущий ремонт: 12,4 % и 4,8 %, возврат, исправление. */
    private void september() {
        accepted(act("lebedeva", "vent-4012", "request_repair", Map.of(),
                Map.of(DATE, "14.09.2026", WORK, "Внеплановое ТО (текущий ремонт)",
                        "remark", "Заявка отделения на уход точности дозирования")), "maintenance");
        accepted(act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 12.4),
                Map.of(DATE, "14.09.2026", "remark", "Отклонение подачи объёма 12,4 % выше 10 %")),
                "maintenance");
        accepted(act("titov", "sensor-dk11", "record_measurement", Map.of("accuracy", 4.8),
                Map.of(DATE, "14.09.2026", "remark", "Погрешность ДК-11 4,8 % выше 3,0 %")), "calibration");
        accepted(act("gromov", "vent-4012", "works_completed", Map.of(),
                Map.of(PERFORMER, "Громов Д. А., инженер по медтехнике")), "inspection");
        rejected(act("lebedeva", "vent-4012", "accept", Map.of(),
                Map.of("remark", "Отклонение объёма и погрешность датчика вне допуска")),
                "Transition condition is false");
        accepted(act("lebedeva", "vent-4012", "return_for_rework", Map.of(),
                Map.of("remark", "Чистка клапана выдоха и стендовая калибровка ДК-11")), "maintenance");
        // The same measurement is still out of tolerance, so a confirmation step cannot pass.
        rejected(act("titov", "sensor-dk11", "calibrate"), "Transition condition is false");
        accepted(act("titov", "sensor-dk11", "replace_cell", Map.of("accuracy", 1.4),
                Map.of("remark", "Стендовая калибровка ДК-11")), "calibration");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 3.8),
                Map.of(PARTS, "Мембрана клапана выдоха — 1 шт.")), "maintenance");
        accepted(act("titov", "battery-bp04", "record_measurement", Map.of("capacity", 88),
                Map.of(DATE, "14.09.2026", WORK, "Тест АКБ БП-04")), "charging");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed", Map.of(),
                Map.of(PERFORMER, "Громов Д. А., инженер по медтехнике")), "inspection");
        accepted(act("lebedeva", "vent-4012", "accept", Map.of(),
                Map.of(DECISION, "Дефекты устранены, самотестирование пройдено, допущен к эксплуатации",
                        "accepted_by", "Лебедева М. С., зав. ОРИТ № 1")), "operating");
    }

    /** 03.11.2026, ИВЛ-5108, повторное ТО-1: дефектов нет, запчасти не менялись. */
    private void november() {
        accepted(act("titov", "vent-5108", "begin_maintenance", Map.of(),
                Map.of(DATE, "03.11.2026", WORK, "Периодическое ТО (ТО-1)")), "maintenance");
        accepted(act("titov", "vent-5108", "adjust_device", Map.of("volume_deviation", 7.0),
                Map.of(DATE, "03.11.2026")), "maintenance");
        accepted(act("titov", "sensor-dk25", "record_measurement", Map.of("accuracy", 1.5),
                Map.of(DATE, "03.11.2026")), "calibration");
        accepted(act("titov", "sensor-dk25", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp19", "record_measurement", Map.of("capacity", 91),
                Map.of(DATE, "03.11.2026")), "charging");
        accepted(act("titov", "battery-bp19", "confirm_charge"), "serviceable");
        accepted(act("titov", "vent-5108", "works_completed", Map.of(),
                Map.of(PERFORMER, "Титов Р. О., сервисный инженер",
                        PARTS, "Не менялись")), "inspection");
        accepted(act("karpov", "vent-5108", "accept", Map.of(),
                Map.of(DECISION, "Изделие исправно, допущено к эксплуатации",
                        "accepted_by", "Карпов В. Н., ст. фельдшер СМП")), "operating");
    }

    // --- regression tests for the bugs found in review -----------------------

    @Test
    void aDefectReportedWhileTheOwnerIsAlreadyInMaintenanceDoesNotLoseItsEvent() {
        startAll();
        accepted(act("gromov", "vent-5108", "begin_maintenance"), "maintenance");
        // The battery is charging after the start event; a defect found in that state must still
        // reach the owner, otherwise the delivery is silently refused and the defect is lost.
        accepted(act("titov", "battery-bp19", "report_fault"), "fault");
        int deliveries = log.size();
        accepted(act("titov", "battery-bp19", "take_for_charge"), "charging");
        assertEquals(deliveries + 1, log.size(), "repair commands do not emit anything");
        accepted(act("titov", "battery-bp19", "replace_module"), "serviceable");
        accepted(act("titov", "sensor-dk25", "calibrate"), "serviceable");
        accepted(act("gromov", "vent-5108", "works_completed"), "inspection");
        accepted(act("karpov", "vent-5108", "accept"), "operating");
        // No delivery in the whole cycle was refused.
        assertTrue(log.stream().filter(entry -> "event".equals(entry.kind()))
                .allMatch(entry -> "accepted".equals(entry.result())), "event deliveries must be accepted");
    }

    @Test
    void aDefectReportedFromTheCalibrationStateStillReachesTheOwner() {
        startAll();
        accepted(act("gromov", "vent-4087", "begin_maintenance"), "maintenance");
        // The sensor is in calibration; a worse measurement is found and reported as a fault.
        accepted(act("titov", "sensor-dk18", "record_measurement", Map.of("accuracy", 7.9)), "calibration");
        accepted(act("titov", "sensor-dk18", "report_fault"), "fault");
        assertEquals("maintenance", engine.instance("vent-4087").state());
        assertTrue(log.stream().filter(entry -> "event".equals(entry.kind()))
                .allMatch(entry -> "accepted".equals(entry.result())));
        accepted(act("titov", "sensor-dk18", "take_for_calibration"), "calibration");
        accepted(act("titov", "sensor-dk18", "replace_cell", Map.of("accuracy", 1.1)), "calibration");
        accepted(act("titov", "sensor-dk18", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp08", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4087", "works_completed"), "inspection");
        accepted(act("sokolova", "vent-4087", "accept"), "operating");
    }

    @Test
    void theConfirmationOfANodeIsJudgedByTheValueItWrites() {
        startAll();
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        // Calibrating with a bad new measurement must not pass, but the bad value is still recorded
        // for the defect report, so a separate measurement step keeps that possibility.
        rejected(act("titov", "sensor-dk11", "calibrate", Map.of("accuracy", 4.8)),
                "Transition condition is false");
        assertEquals(1.2, ((Number) catalog.object("sensor-dk11").values().get("accuracy")).doubleValue());
        assertEquals("calibration", engine.instance("sensor-dk11").state());
        accepted(act("titov", "sensor-dk11", "record_measurement", Map.of("accuracy", 4.8)), "calibration");
        assertEquals(4.8, ((Number) catalog.object("sensor-dk11").values().get("accuracy")).doubleValue());
        rejected(act("titov", "sensor-dk11", "calibrate"), "Transition condition is false");
        accepted(act("titov", "sensor-dk11", "calibrate", Map.of("accuracy", 1.1)), "serviceable");
        assertEquals(1.1, ((Number) catalog.object("sensor-dk11").values().get("accuracy")).doubleValue());
    }

    @Test
    void twoSignaturesAreNeededAndTheInspectorCannotSignTheWork() {
        startAll();
        accepted(act("gromov", "vent-4012", "begin_maintenance"), "maintenance");
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        // The accepting representative may not sign the executor's part.
        rejected(act("lebedeva", "vent-4012", "works_completed"), "Required role: [engineer, metrologist]");
        // The executor may not accept the work.
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        rejected(act("gromov", "vent-4012", "accept"), "Required role: [inspector]");
        accepted(act("lebedeva", "vent-4012", "accept"), "operating");
    }

    @Test
    void aLaterCycleWithABadMeasurementNeedsTheDefectToBeEliminated() {
        startAll();
        accepted(act("lebedeva", "vent-4012", "request_repair"), "maintenance");
        accepted(act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 12.4)), "maintenance");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        // The request event already moved both nodes to calibration/charging; a calibrated sensor
        // does not help while the device deviation stays out of tolerance.
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        rejected(act("lebedeva", "vent-4012", "accept"), "Transition condition is false");
        accepted(act("lebedeva", "vent-4012", "return_for_rework"), "maintenance");
        accepted(act("gromov", "vent-4012", "adjust_device", Map.of("volume_deviation", 3.8)), "maintenance");
        // The return event sends the nodes back for a repeat check.
        accepted(act("titov", "sensor-dk11", "calibrate"), "serviceable");
        accepted(act("titov", "battery-bp04", "confirm_charge"), "serviceable");
        accepted(act("gromov", "vent-4012", "works_completed"), "inspection");
        accepted(act("lebedeva", "vent-4012", "accept"), "operating");
    }

    @Test
    void criticalMeasurementsStayInTheJournalEvenWhenTheyAreRejected() {
        startAll();
        accepted(act("gromov", "vent-5108", "begin_maintenance"), "maintenance");
        // An invalid measurement type is refused and changes nothing.
        var badType = act("gromov", "vent-5108", "adjust_device", Map.of("volume_deviation", "много"));
        rejected(badType, "Expected number: volume_deviation");
        assertEquals(8.5, ((Number) catalog.object("vent-5108").values().get("volume_deviation")).doubleValue());
        // A valid but clearly out-of-tolerance value is recorded: it is the paper "выявлено 20 %".
        var recorded = act("gromov", "vent-5108", "adjust_device", Map.of("volume_deviation", 20));
        accepted(recorded, "maintenance");
        assertEquals("volume_deviation", recorded.changes().getFirst().parameter());
        assertEquals(8.5, ((Number) recorded.changes().getFirst().before()).doubleValue());
        assertEquals(20, ((Number) recorded.changes().getFirst().after()).intValue());
    }

    // --- helpers -------------------------------------------------------------

    private void startAll() {
        accepted(start("gromov", "vent-4012"), "operating");
        accepted(start("titov", "sensor-dk11"), "serviceable");
        accepted(start("titov", "battery-bp04"), "serviceable");
        accepted(start("titov", "vent-4087"), "operating");
        accepted(start("titov", "sensor-dk18"), "serviceable");
        accepted(start("titov", "battery-bp08"), "serviceable");
        accepted(start("gromov", "vent-5108"), "operating");
        accepted(start("titov", "sensor-dk25"), "serviceable");
        accepted(start("titov", "battery-bp19"), "serviceable");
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
        return act(user, object, action, Map.of(), Map.of());
    }

    private ProcessService.Result act(String user, String object, String action, Map<String, Object> values) {
        return act(user, object, action, values, Map.of());
    }

    private ProcessService.Result act(String user, String object, String action,
                                      Map<String, Object> values, Map<String, Object> metadata) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("type", "action");
        command.put("user", user);
        command.put("object", object);
        command.put("action", action);
        if (!values.isEmpty()) {
            command.put("values", values);
        }
        if (!metadata.isEmpty()) {
            command.put("metadata", metadata);
        }
        return send(command);
    }

    private void accepted(ProcessService.Result result, String state) {
        assertEquals("accepted", result.result(), result.reason());
        assertEquals(state, result.stateAfter());
    }

    private void rejected(ProcessService.Result result, String reason) {
        assertEquals("rejected", result.result());
        assertEquals(reason, result.reason());
        assertEquals(result.stateBefore(), result.stateAfter());
        assertTrue(result.changes().isEmpty());
    }

    private static long countAccepted(List<JsonNode> entries, String object, String from, String to) {
        return entries.stream()
                .filter(entry -> "command".equals(entry.get("kind").asString()))
                .filter(entry -> "accepted".equals(entry.get("result").asString()))
                .filter(entry -> object.equals(entry.get("object").asString()))
                .filter(entry -> from.equals(entry.path("state_before").asString()))
                .filter(entry -> to.equals(entry.path("state_after").asString()))
                .count();
    }

    private static List<String> changes(List<JsonNode> entries) {
        List<String> changes = new ArrayList<>();
        for (JsonNode entry : entries) {
            for (JsonNode change : entry.path("changes")) {
                changes.add(change.get("parameter").asString() + ":"
                        + change.get("before").asString() + "->" + change.get("after").asString());
            }
        }
        return changes;
    }
}
