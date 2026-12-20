package ru.spbsetu.moipis.process;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.spbsetu.moipis.model.Model.Instance;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** Parses commands, executes them and writes one audit entry for each result. */
public final class ProcessService {
    private final ProcessEngine engine;
    private final AuditLog audit;
    private final JsonMapper mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public ProcessService(ProcessEngine engine, AuditLog audit) {
        this.engine = engine;
        this.audit = audit;
    }

    public synchronized Result sendJson(String source) {
        Object message;
        try {
            message = mapper.readValue(source, Object.class);
        } catch (RuntimeException exception) {
            var result = new Result(UUID.randomUUID(), null, "command", null, source, null, null,
                    null, null, "error", "Invalid JSON command", null);
            audit.write(result);
            return result;
        }
        return send(message);
    }

    public synchronized Result send(Object message) {
        String user = field(message, "user");
        String object = field(message, "object");
        var queue = new ArrayDeque<Pending>();
        Result command = step(message, user, object, null, null, queue,
                () -> parseCommand(message).execute(engine));
        while (!queue.isEmpty()) {
            Pending pending = queue.removeFirst();
            var event = pending.event();
            step(null, null, event.recipient(), event, pending.parentId(), queue, () -> engine.deliver(event));
        }
        return command;
    }

    private record Pending(ProcessEngine.Event event, UUID parentId) {}

    private Result step(Object message, String user, String object, ProcessEngine.Event event, UUID parentId,
                        ArrayDeque<Pending> queue, Supplier<ProcessEngine.Execution> execute) {
        UUID id = UUID.randomUUID();
        String stateBefore = state(object);
        String status = "accepted";
        String reason = null;
        ProcessEngine.Change change = null;
        try {
            var execution = execute.get();
            change = execution.change();
            for (var emitted : execution.events()) {
                queue.addLast(new Pending(emitted, id));
            }
        } catch (ProcessEngine.Rejected exception) {
            status = "rejected";
            reason = exception.getMessage();
        } catch (RuntimeException exception) {
            status = "error";
            reason = exception.getMessage();
        }
        var result = new Result(id, parentId, event == null ? "command" : "event", event,
                message, user, object, stateBefore, state(object), status, reason, change);
        audit.write(result);
        return result;
    }

    private Command parseCommand(Object message) {
        String type = required(message, "type");
        String user = required(message, "user");
        String object = required(message, "object");
        var fields = (Map<?, ?>) message;
        if (fields.containsKey("metadata") && !(fields.get("metadata") instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Expected metadata object");
        }
        BigDecimal value = null;
        if (fields.containsKey("value")) {
            if (!type.equals("action") || !(fields.get("value") instanceof Number number)) {
                throw new IllegalArgumentException("Expected numeric action value");
            }
            value = new BigDecimal(number.toString());
        }

        return switch (type) {
            case "start" -> new Start(user, object);
            case "action" -> new Action(user, object, required(message, "action"), value);
            default -> throw new IllegalArgumentException("Unknown command type: " + type);
        };
    }

    private String state(String objectId) {
        Instance instance = engine.instance(objectId);
        return instance == null ? null : instance.state();
    }

    private static String field(Object message, String key) {
        if (message instanceof Map<?, ?> fields && fields.get(key) instanceof String value) {
            return value;
        }
        return null;
    }

    private static String required(Object message, String key) {
        String value = field(message, key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Required string field: " + key);
        }
        return value;
    }

    public record Result(
            UUID id,
            @JsonProperty("parent_id") UUID parentId,
            String kind,
            ProcessEngine.Event event,
            Object command,
            String user,
            String object,
            @JsonProperty("state_before") String stateBefore,
            @JsonProperty("state_after") String stateAfter,
            String result,
            String reason,
            ProcessEngine.Change change
    ) {}

    public sealed interface Command permits Start, Action {
        ProcessEngine.Execution execute(ProcessEngine engine);
    }

    public record Start(String user, String object) implements Command {
        @Override
        public ProcessEngine.Execution execute(ProcessEngine engine) {
            return engine.execute("start", user, object, null, null);
        }
    }

    public record Action(String user, String object, String action, BigDecimal value) implements Command {
        @Override
        public ProcessEngine.Execution execute(ProcessEngine engine) {
            return engine.execute("action", user, object, action, value);
        }
    }
}
