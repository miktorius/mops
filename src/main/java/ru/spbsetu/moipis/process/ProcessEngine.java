package ru.spbsetu.moipis.process;

import ru.spbsetu.moipis.model.Catalog;
import ru.spbsetu.moipis.model.Model.Instance;
import ru.spbsetu.moipis.model.Model.Parameter;
import ru.spbsetu.moipis.model.Model.State;
import ru.spbsetu.moipis.model.Model.Template;
import ru.spbsetu.moipis.model.Model.Transition;
import ru.spbsetu.moipis.model.Model.User;
import ru.spbsetu.moipis.model.ObjectState;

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
                        || (transition.onEvent() != null) != (transition.source() != null || transition.sources() != null)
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

    /** One technical measurement actually changed by a step: the "before -> after" of the journal. */
    public record Change(String parameter, Object before, Object after) {}

    /** Events to deliver and measurements written by one successful step. */
    public record Outcome(List<Event> events, List<Change> changes) {
        static Outcome none() {
            return new Outcome(List.of(), List.of());
        }
    }

    public Outcome execute(String type, String userId, String objectId, String action) {
        return execute(type, userId, objectId, action, Map.of());
    }

    /**
     * A single user step. Optional {@code values} rewrite writable measurements of the object and are
     * applied only when the whole step succeeds.
     */
    public Outcome execute(String type, String userId, String objectId, String action, Map<String, Object> values) {
        User user = catalog.user(userId);
        ObjectState object = catalog.state(objectId);
        require(user != null, "Unknown user: " + userId);
        require(object != null, "Unknown object: " + objectId);

        Template template = catalog.template(object.classId());
        require(template != null, "No template for class: " + object.classId());

        Map<String, Object> measurements = values == null ? Map.of() : values;
        if (type.equals("start")) {
            return start(user, object, template, measurements);
        }
        require("action".equals(type) && action != null, "Invalid action command");
        return act(user, object, action, template, measurements);
    }

    public Instance instance(String objectId) {
        return instances.get(objectId);
    }

    public List<Instance> instances() {
        return List.copyOf(instances.values());
    }

    private Outcome start(User user, ObjectState object, Template template, Map<String, Object> values) {
        require(!instances.containsKey(object.id()), "Process already started");
        authorize(user, template.createRoles());

        Staged staged = stage(object, template, user, values, Map.of());
        State initialState = template.states().stream()
                .filter(State::initial)
                .findFirst()
                .orElseThrow();
        staged.applyTo(object);
        var instance = new Instance(object.id(), template.process(), initialState.id(), null);
        instances.put(object.id(), instance);
        return new Outcome(List.of(), staged.changes());
    }

    private Outcome act(User user, ObjectState object, String action, Template template, Map<String, Object> values) {
        Instance current = instances.get(object.id());
        require(current != null, "Process not started");

        State currentState = template.states().stream()
                .filter(state -> state.id().equals(current.state()))
                .findFirst()
                .orElseThrow();
        require(!currentState.terminal(), "Process is completed");

        return transition(template, current, action, action, currentState,
                candidate -> action.equals(candidate.action()), user, values);
    }

    public Outcome deliver(Event event) {
        Instance current = instance(event.recipient());
        require(current != null, "Process not started");
        ObjectState recipient = catalog.state(event.recipient());
        Template template = catalog.template(recipient.classId());
        State currentState = template.states().stream()
                .filter(state -> state.id().equals(current.state()))
                .findFirst()
                .orElseThrow();
        require(!currentState.terminal(), "Process is completed");
        return transition(template, current, event.event(), current.lastAction(), currentState,
                candidate -> event.event().equals(candidate.onEvent())
                        && candidate.allowedSenders().stream()
                        .anyMatch(link -> recipient.members(link).contains(event.source())),
                null, Map.of());
    }

    private Outcome transition(Template template, Instance current, String trigger, String lastAction,
                               State currentState, java.util.function.Predicate<Transition> accepts,
                               User user, Map<String, Object> values) {
        List<Transition> candidates = list(template.transitions()).stream()
                .filter(candidate -> candidate.from().equals(current.state()))
                .filter(accepts)
                .toList();
        require(!candidates.isEmpty(), "No matching transition: " + trigger);
        ObjectState object = catalog.state(current.object());

        // Every change is validated and staged first; the object is mutated only after the whole
        // step is known to be applicable. Conditions see the projected measurements, so a step that
        // writes a value is judged by what it would write, not by the value it replaces. Roles are
        // checked per candidate: a transition may narrow the roles of the state it leaves.
        Rejected denied = null;
        Rejected invalid = null;
        boolean eligible = false;
        List<Match> matches = new ArrayList<>();
        for (Transition candidate : candidates) {
            try {
                // Role restrictions may be attached to the transition itself; otherwise the state governs.
                if (user != null) {
                    authorize(user, list(candidate.roles()).isEmpty() ? currentState.roles() : candidate.roles());
                }
            } catch (Rejected rejected) {
                if (denied == null) {
                    denied = rejected;
                }
                continue;
            }
            eligible = true;
            try {
                Staged staged = stage(object, template, user, values,
                        candidate.set() == null ? Map.of() : new LinkedHashMap<>(candidate.set()));
                if (conditions.get(candidate).evaluate(object.snapshot(staged.values()))) {
                    matches.add(new Match(candidate, staged));
                }
            } catch (Rejected rejected) {
                if (invalid == null) {
                    invalid = rejected;
                }
            }
        }
        if (matches.isEmpty()) {
            if (invalid != null) {
                throw invalid;
            }
            if (!eligible && denied != null) {
                throw denied;
            }
            throw new Rejected("Transition condition is false");
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("Ambiguous transition: " + trigger);
        }
        Transition selected = matches.getFirst().transition();
        Staged staged = matches.getFirst().staged();

        List<Event> events = new ArrayList<>();
        for (var emission : list(selected.emit())) {
            var recipients = object.members(emission.to());
            require(!recipients.isEmpty(), "No recipients for link: " + emission.to());
            for (String recipient : recipients) {
                events.add(new Event(emission.event(), object.id(), recipient));
            }
        }
        staged.applyTo(object);
        instances.put(object.id(), new Instance(object.id(), template.process(), selected.to(), lastAction));
        return new Outcome(events, staged.changes());
    }

    private record Match(Transition transition, Staged staged) {}

    /** Validated measurements of one step: computed without touching the object. */
    private record Staged(Map<String, Object> values, List<Change> changes) {
        void applyTo(ObjectState object) {
            values.forEach(object::put);
        }
    }

    /**
     * Validates and stages measurements declared as writable. Wire values from a command are
     * additional to the declarative {@code set} of the selected transition; both are checked the
     * same way, and a value from the command wins over the same key in {@code set}. When a user
     * triggers a step that changes any measurement, the update role is required for both sources;
     * event deliveries have no user and apply {@code set} as a system reaction.
     */
    private Staged stage(ObjectState object, Template template, User user, Map<String, Object> values,
                         Map<String, Object> declared) {
        Map<String, Object> requested = new LinkedHashMap<>(declared);
        if (values != null) {
            requested.putAll(values);
        }
        if (user != null && !requested.isEmpty()) {
            require(!list(template.updateRoles()).isEmpty()
                            && list(user.roles()).stream().anyMatch(list(template.updateRoles())::contains),
                    "Required role to change measurements: " + list(template.updateRoles()));
        }

        Map<String, Object> projected = new LinkedHashMap<>();
        List<Change> changes = new ArrayList<>();
        for (Map.Entry<String, Object> entry : requested.entrySet()) {
            String id = entry.getKey();
            Parameter parameter = catalog.parameter(object.classId(), id);
            require(parameter != null, "Unknown parameter: " + id);
            require(!Catalog.isComposition(parameter), "Not a measurement: " + id);
            require(parameter.writable(), "Parameter is not writable: " + id);
            Object value = coerce(parameter, entry.getValue());
            Object before = projected.containsKey(id) ? projected.get(id) : object.value(id);
            projected.put(id, value);
            if (before != null ? !same(before, value) : value != null) {
                changes.add(new Change(id, before, value));
            }
        }
        return new Staged(projected, List.copyOf(changes));
    }

    /**
     * Type-checks a measurement. The range of a parameter is a tolerance checked by {@code in_range}
     * predicates, so an out-of-tolerance measurement is recorded and then rejected at acceptance.
     */
    private Object coerce(Parameter parameter, Object value) {
        if (value == null) {
            return null;
        }
        if (parameter.type().equals("string")) {
            require(value instanceof String, "Expected string: " + parameter.id());
            return value;
        }
        require(value instanceof Number, "Expected number: " + parameter.id());
        BigDecimal decimal = new BigDecimal(value.toString());
        if (parameter.type().equals("integer")) {
            require(decimal.stripTrailingZeros().scale() <= 0, "Expected integer: " + parameter.id());
        }
        return value;
    }

    private static boolean same(Object left, Object right) {
        if (left instanceof Number l && right instanceof Number r) {
            return new BigDecimal(l.toString()).compareTo(new BigDecimal(r.toString())) == 0;
        }
        return left.equals(right);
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
