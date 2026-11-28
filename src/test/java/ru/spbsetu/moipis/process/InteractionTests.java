package ru.spbsetu.moipis.process;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.spbsetu.moipis.config.ProcessConfiguration;
import ru.spbsetu.moipis.model.Catalog;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class InteractionTests {
    private String yaml;
    private ProcessEngine engine;
    private ProcessService service;
    private final List<ProcessService.Result> log = new ArrayList<>();

    @BeforeEach
    void load() throws IOException {
        yaml = Files.readString(Path.of("examples/order-review.yaml"));
        configure(yaml);
    }

    private void configure(String source) {
        log.clear();
        engine = new ProcessEngine(new Catalog(ProcessConfiguration.read(source)));
        service = new ProcessService(engine, log::add);
    }

    private void start(String user, String object) {
        assertEquals("accepted", service.send(Map.of("type", "start", "user", user, "object", object)).result());
    }

    private ProcessService.Result act(String user, String object, String action) {
        return service.send(Map.of("type", "action", "user", user, "object", object, "action", action));
    }

    private void readyOrder() {
        start("anna", "order-1");
        start("boris", "company-1");
        assertEquals("accepted", act("boris", "company-1", "approve").result());
        assertEquals("ready", act("anna", "order-1", "submit").stateAfter());
    }

    private void assertDelivery(ProcessService.Result source, String result, String stateAfter) {
        var delivery = log.getLast();
        assertEquals("accepted", source.result());
        assertEquals("checking", engine.instance("company-1").state());
        assertEquals(source.id(), delivery.parentId());
        assertEquals("event", delivery.kind());
        assertNull(delivery.user());
        assertNull(delivery.command());
        assertEquals(new ProcessEngine.Event("customer_changed", "company-1", "order-1"), delivery.event());
        assertEquals(result, delivery.result());
        assertEquals("ready", delivery.stateBefore());
        assertEquals(stateAfter, delivery.stateAfter());
        assertEquals(stateAfter, engine.instance("order-1").state());
        assertEquals("submit", engine.instance("order-1").lastAction());
        if (!result.equals("accepted")) assertNotNull(delivery.reason());
    }

    @Test
    void retriesOrderAndCorrelatesAutomaticReturn() {
        start("anna", "order-1");
        assertEquals("rejected", act("anna", "order-1", "submit").result());
        start("boris", "company-1");
        assertEquals("rejected", act("anna", "order-1", "submit").result());
        assertEquals("verified", act("boris", "company-1", "approve").stateAfter());
        assertEquals("preparing", engine.instance("order-1").state());
        assertEquals("ready", act("anna", "order-1", "submit").stateAfter());
        var source = act("boris", "company-1", "revise");
        var delivery = log.getLast();
        assertEquals(source.id(), delivery.parentId());
        assertEquals("event", delivery.kind());
        assertEquals(new ProcessEngine.Event("customer_changed", "company-1", "order-1"), delivery.event());
        assertEquals("ready", delivery.stateBefore());
        assertEquals("preparing", delivery.stateAfter());
        assertEquals("submit", engine.instance("order-1").lastAction());
        act("boris", "company-1", "approve");
        act("anna", "order-1", "submit");
        assertEquals("done", act("anna", "order-1", "confirm").stateAfter());
        act("boris", "company-1", "revise");
        assertEquals("Process is completed", log.getLast().reason());
    }

    @Test
    void failureAtRecipientDoesNotRollBackSource() {
        start("boris", "company-1");
        act("boris", "company-1", "approve");
        var source = act("boris", "company-1", "revise");
        assertEquals("accepted", source.result());
        assertEquals("checking", engine.instance("company-1").state());
        assertEquals("rejected", log.getLast().result());
        assertEquals("Process not started", log.getLast().reason());
        assertEquals(source.id(), log.getLast().parentId());
    }

    @Test
    void missingRecipientsRejectsSourceAndEmitsNothing() {
        configure(yaml.replace("orders: [order-1]", "orders: []"));
        start("boris", "company-1");
        act("boris", "company-1", "approve");
        assertEquals("rejected", act("boris", "company-1", "revise").result());
        assertEquals("verified", engine.instance("company-1").state());
        assertEquals("approve", engine.instance("company-1").lastAction());
        assertEquals(3, log.size());
    }

    @Test
    void undefinedLastActionFailsInequalityEvenAfterStart() {
        configure(yaml.replace("operator: '=', value: approve", "operator: '!=', value: revise")
                .replace("amount_valid, verified, approved", "approved"));
        start("anna", "order-1");
        assertEquals("rejected", act("anna", "order-1", "submit").result());
        start("boris", "company-1");
        assertEquals("rejected", act("anna", "order-1", "submit").result());
        act("boris", "company-1", "approve");
        assertEquals("accepted", act("anna", "order-1", "submit").result());
    }

    @Test
    void drainsFanoutBeforeChildEventEvenAfterRejectedDelivery() {
        configure(yaml.replace("orders: [order-1]", "orders: [order-1, order-2]")
                .replace("  - id: company-1", "  - {id: order-2, class: order}\n  - id: company-1")
                .replace("source: customer, to: preparing}", "source: customer, to: preparing, emit: [{event: returned, to: customer}]}"));
        start("anna", "order-1");
        start("boris", "company-1");
        act("boris", "company-1", "approve");
        act("anna", "order-1", "submit");
        var source = act("boris", "company-1", "revise");
        var deliveries = log.stream().filter(entry -> entry.kind().equals("event")).toList();
        assertEquals(List.of("order-1", "order-2", "company-1"), deliveries.stream().map(ProcessService.Result::object).toList());
        assertEquals(List.of("accepted", "rejected", "rejected"), deliveries.stream().map(ProcessService.Result::result).toList());
        assertEquals(List.of(source.id(), source.id(), deliveries.getFirst().id()),
                deliveries.stream().map(ProcessService.Result::parentId).toList());
    }

    @Test
    void missingAndEmptyProcessLinksAreFalseForBothAggregatesAndCanBeNegated() {
        for (String links : List.of("links: {}", "links: {customer: []}")) {
            for (String aggregate : List.of("all", "any")) {
                String model = yaml.replace("links: {customer: [company-1]}", links)
                        .replace("aggregate: all", "aggregate: " + aggregate)
                        .replace("amount_valid, verified, approved", "verified");
                configure(model);
                start("anna", "order-1");
                assertEquals("rejected", act("anna", "order-1", "submit").result());
                assertEquals("preparing", engine.instance("order-1").state());
                assertNull(engine.instance("order-1").lastAction());

                configure(model.replace("condition: [[verified]]", "condition: [[not verified]]"));
                start("anna", "order-1");
                assertEquals("ready", act("anna", "order-1", "submit").stateAfter());
            }
        }
    }

    @Test
    void processStateIsAvailableImmediatelyAfterStart() {
        configure(yaml.replace("value: verified, aggregate:", "value: checking, aggregate:")
                .replace("amount_valid, verified, approved", "verified"));
        start("anna", "order-1");
        assertEquals("rejected", act("anna", "order-1", "submit").result());
        start("boris", "company-1");
        assertNull(engine.instance("company-1").lastAction());
        assertEquals("ready", act("anna", "order-1", "submit").stateAfter());
    }

    @Test
    void allAndAnyReadEveryLinkedProcessAndUseFreshDecisions() {
        String model = yaml.replace("customer: [company-1]", "customer: [company-1, company-2]")
                .replace("  - id: company-1", "  - {id: company-2, class: company}\n  - id: company-1");
        for (String aggregate : List.of("all", "any")) {
            configure(model.replace("aggregate: all", "aggregate: " + aggregate));
            start("anna", "order-1");
            start("boris", "company-1");
            assertEquals("accepted", act("boris", "company-1", "approve").result());
            if (aggregate.equals("all")) {
                assertEquals("rejected", act("anna", "order-1", "submit").result());
                start("boris", "company-2");
                assertEquals("rejected", act("anna", "order-1", "submit").result());
                assertEquals("accepted", act("boris", "company-2", "approve").result());
            }
            assertEquals("ready", act("anna", "order-1", "submit").stateAfter());
        }
    }

    @Test
    void recipientMustExplicitlyAllowTheSender() {
        // The company still names the order as a recipient; the order names no allowed sender.
        configure(yaml.replace("source: customer", "source: absent_sender_link"));
        readyOrder();
        int before = log.size();
        assertDelivery(act("boris", "company-1", "revise"), "rejected", "ready");
        assertEquals(before + 2, log.size());
    }

    @Test
    void eventWithoutMatchingHandlerIsRejectedAndNotRetried() {
        configure(yaml.replace("on_event: customer_changed", "on_event: another_event"));
        readyOrder();
        assertDelivery(act("boris", "company-1", "revise"), "rejected", "ready");
        assertEquals("accepted", act("boris", "company-1", "approve").result());
        assertEquals("command", log.getLast().kind());
        assertEquals(1, log.stream().filter(entry -> entry.kind().equals("event")).count());
        assertEquals("ready", engine.instance("order-1").state());
    }

    @Test
    void eventConditionUsesRecipientParametersAndPreservesStateOnFailure() {
        for (int amount : List.of(5000, 200000)) {
            configure(yaml.replace("amount: 5000", "amount: " + amount)
                    .replace("amount_valid, verified, approved", "verified, approved")
                    .replace("source: customer, to: preparing}",
                            "source: customer, to: preparing, condition: [[amount_valid]]}"));
            readyOrder();
            assertDelivery(act("boris", "company-1", "revise"),
                    amount == 5000 ? "accepted" : "rejected",
                    amount == 5000 ? "preparing" : "ready");
        }
    }

    @Test
    void ambiguousEventHandlersAreAuditedWithoutChangingRecipientOrEmittingChildren() {
        String handler = "      - {from: ready, on_event: customer_changed, source: customer, to: preparing}";
        String emittingHandler = handler.replace("to: preparing}",
                "to: preparing, emit: [{event: returned, to: customer}]}");
        configure(yaml.replace(handler, emittingHandler + "\n" + emittingHandler));
        readyOrder();
        int before = log.size();
        assertDelivery(act("boris", "company-1", "revise"), "error", "ready");
        assertTrue(log.getLast().reason().contains("Ambiguous"));
        assertEquals(before + 2, log.size());
    }

    @Test
    void rejectedSourceActionEmitsNothingAndPreservesLastDecision() {
        readyOrder();
        var before = engine.instance("company-1");
        int count = log.size();
        assertEquals("rejected", act("anna", "company-1", "revise").result());
        assertEquals(before, engine.instance("company-1"));
        assertEquals("ready", engine.instance("order-1").state());
        assertEquals(count + 1, log.size());
        assertEquals("command", log.getLast().kind());
    }

    @Test
    void missingLinkInLaterEmissionRejectsWholeSourceStep() {
        configure(yaml.replace("emit: [{event: customer_changed, to: orders}]",
                "emit: [{event: customer_changed, to: orders}, {event: extra, to: missing_link}]"));
        readyOrder();
        var before = engine.instance("company-1");
        int count = log.size();
        assertEquals("rejected", act("boris", "company-1", "revise").result());
        assertEquals(before, engine.instance("company-1"));
        assertEquals("ready", engine.instance("order-1").state());
        assertEquals(count + 1, log.size());
    }

    @Test
    void externalInputCannotInjectEventsOrUseThemAsActions() {
        readyOrder();
        var before = engine.instances();
        int count = log.size();
        var injected = service.send(Map.of("type", "event", "user", "anna", "object", "order-1",
                "event", "customer_changed", "source", "company-1"));
        assertEquals("error", injected.result());
        assertEquals("command", injected.kind());
        assertEquals("rejected", act("anna", "order-1", "customer_changed").result());
        assertEquals(before, engine.instances());
        assertEquals(count + 2, log.size());
        assertTrue(log.stream().noneMatch(entry -> entry.kind().equals("event")));
    }

    @Test
    void jsonLinesPersistsEventOutcomesAndTheirCausalParents(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("interactions.jsonl");
        ProcessService.Result first;
        ProcessService.Result second;
        try (var audit = new AuditLog.JsonLines(file)) {
            service = new ProcessService(engine, audit);
            readyOrder();
            first = act("boris", "company-1", "revise");
            assertEquals("accepted", first.result());
            assertEquals("preparing", engine.instance("order-1").state());
            assertEquals("accepted", act("boris", "company-1", "approve").result());
            second = act("boris", "company-1", "revise");
            assertEquals("accepted", second.result());
        }
        var mapper = JsonMapper.builder().build();
        var entries = Files.readAllLines(file).stream().map(mapper::readTree).toList();
        var events = entries.stream().filter(entry -> entry.get("kind").asString().equals("event")).toList();
        assertEquals(9, entries.size());
        assertEquals(2, events.size());
        assertEquals(List.of("accepted", "rejected"),
                events.stream().map(entry -> entry.get("result").asString()).toList());
        assertEquals(List.of(first.id().toString(), second.id().toString()),
                events.stream().map(entry -> entry.get("parent_id").asString()).toList());
        assertEquals("ready", events.getFirst().get("state_before").asString());
        assertEquals("preparing", events.getFirst().get("state_after").asString());
        assertNotNull(events.getLast().get("reason").asString());
        for (var event : events) {
            assertEquals("customer_changed", event.get("event").get("event").asString());
            assertEquals("company-1", event.get("event").get("source").asString());
            assertEquals("order-1", event.get("event").get("recipient").asString());
            assertTrue(event.get("user").isNull());
            assertTrue(event.get("command").isNull());
            assertTrue(entries.stream().anyMatch(parent -> parent.get("id").equals(event.get("parent_id"))));
        }
    }
}
