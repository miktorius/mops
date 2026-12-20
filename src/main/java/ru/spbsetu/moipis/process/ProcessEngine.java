package ru.spbsetu.moipis.process;

import ru.spbsetu.moipis.model.Catalog;
import ru.spbsetu.moipis.model.Model.Instance;
import ru.spbsetu.moipis.model.Model.State;
import ru.spbsetu.moipis.model.Model.Template;
import ru.spbsetu.moipis.model.Model.Transition;
import ru.spbsetu.moipis.model.Model.User;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ru.spbsetu.moipis.model.Catalog.list;

/** Executes processes synchronously and stores their current states separately from templates. */
public final class ProcessEngine {
    private final Catalog catalog;
    private final Map<String, Instance> instances = new LinkedHashMap<>();
    private final Map<Transition, Conditions.Expression> conditions = new IdentityHashMap<>();

    public ProcessEngine(Catalog catalog) {
        this(catalog, new Conditions(catalog));
    }

    public ProcessEngine(Catalog catalog, Conditions interpreter) {
        this.catalog = catalog;
        for (Template template : list(catalog.configuration().processes())) {
            list(template.predicates()).forEach(interpreter::validate);
            for (Transition transition : list(template.transitions())) {
                if ((transition.action() == null) == (transition.onEvent() == null)
                        || (transition.onEvent() != null) != (transition.source() != null)
                        || template.states().stream().noneMatch(state -> state.id().equals(transition.to()))) {
                    throw new IllegalArgumentException("Invalid transition: " + transition);
                }
                for (var emission : list(transition.emit())) {
                    if (emission.event() == null || emission.to() == null) {
                        throw new IllegalArgumentException("Invalid emission: " + emission);
                    }
                }
                conditions.put(transition, interpreter.compile(template, transition.condition(), this::instance));
            }
        }
    }

    public record Event(String event, String source, String recipient) {}
    public record Change(String parameter, Object before, BigDecimal after) {}
    public record Execution(List<Event> events, Change change) {}

    public Execution execute(String type, String userId, String objectId, String action, BigDecimal value) {
        User user = catalog.user(userId);
        var object = catalog.object(objectId);
        require(user != null, "Unknown user: " + userId);
        require(object != null, "Unknown object: " + objectId);

        Template template = catalog.template(object.classId());
        require(template != null, "No template for class: " + object.classId());

        if (type.equals("start")) {
            start(user, objectId, template);
            return new Execution(List.of(), null);
        }
        require("action".equals(type) && action != null, "Invalid action command");
        return act(user, objectId, action, template, value);
    }

    public Instance instance(String objectId) {
        return instances.get(objectId);
    }

    public List<Instance> instances() {
        return List.copyOf(instances.values());
    }

    private void start(User user, String objectId, Template template) {
        require(!instances.containsKey(objectId), "Process already started");
        authorize(user, template.createRoles());

        State initialState = template.states().stream()
                .filter(State::initial)
                .findFirst()
                .orElseThrow();
        var instance = new Instance(objectId, template.process(), initialState.id(), null);
        instances.put(objectId, instance);
    }

    private Execution act(User user, String objectId, String action, Template template, BigDecimal value) {
        Instance current = instances.get(objectId);
        require(current != null, "Process not started");

        State currentState = template.states().stream()
                .filter(state -> state.id().equals(current.state()))
                .findFirst()
                .orElseThrow();
        require(!currentState.terminal(), "Process is completed");
        authorize(user, currentState.roles());

        String parameter = list(template.actions()).stream()
                .filter(item -> action.equals(item.id()) && item.write() != null)
                .map(item -> item.write()).findFirst().orElse(null);
        if ((parameter == null) != (value == null)) {
            throw new IllegalArgumentException(parameter == null ? "Unexpected value" : "Missing value: " + parameter);
        }
        Change change = parameter == null ? null
                : new Change(parameter, catalog.object(objectId).values().get(parameter), value);
        return transition(template, current, action, action, change,
                candidate -> action.equals(candidate.action()));
    }

    public Execution deliver(Event event) {
        Instance current = instance(event.recipient());
        require(current != null, "Process not started");
        var recipient = catalog.object(event.recipient());
        Template template = catalog.template(recipient.classId());
        require(template.states().stream().noneMatch(state -> state.terminal() && state.id().equals(current.state())),
                "Process is completed");
        return transition(template, current, event.event(), current.lastAction(), null,
                candidate -> event.event().equals(candidate.onEvent()) && recipient.linked(candidate.source()).contains(event.source()));
    }

    private Execution transition(Template template, Instance current, String trigger, String lastAction, Change change,
                                   java.util.function.Predicate<Transition> accepts) {
        List<Transition> candidates = list(template.transitions()).stream()
                .filter(candidate -> candidate.from().equals(current.state()))
                .filter(accepts)
                .toList();
        require(!candidates.isEmpty(), "No matching transition: " + trigger);
        var object = catalog.object(current.object());
        List<Transition> matches = candidates.stream()
                .filter(transition -> conditions.get(transition).evaluate(object))
                .toList();
        require(!matches.isEmpty(), "Transition condition is false");
        if (matches.size() > 1) {
            throw new IllegalStateException("Ambiguous transition: " + trigger);
        }
        Transition selected = matches.getFirst();
        List<Event> events = new ArrayList<>();
        for (var emission : list(selected.emit())) {
            var recipients = object.linked(emission.to());
            require(!recipients.isEmpty(), "No recipients for link: " + emission.to());
            for (String recipient : recipients) {
                events.add(new Event(emission.event(), object.id(), recipient));
            }
        }
        // Check the previous state and all event targets before committing either change.
        if (change != null) catalog.updateNumber(object.id(), change.parameter(), change.after());
        instances.put(object.id(), new Instance(object.id(), template.process(), selected.to(), lastAction));
        return new Execution(events, change);
    }

    private static void authorize(User user, List<String> allowedRoles) {
        boolean hasAllowedRole = list(user.roles()).stream().anyMatch(list(allowedRoles)::contains);
        require(hasAllowedRole, "Required role: " + list(allowedRoles));
    }

    private static void require(boolean allowed, String reason) {
        if (!allowed) {
            throw new Rejected(reason);
        }
    }

    public static final class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message);
        }
    }
}
