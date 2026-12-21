package ru.spbsetu.moipis.process;

import ru.spbsetu.moipis.model.Catalog;
import ru.spbsetu.moipis.model.ObjectState;
import ru.spbsetu.moipis.model.Model.Action;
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
import java.util.Objects;
import java.util.function.Predicate;

import static ru.spbsetu.moipis.model.Catalog.list;

/** Executes processes synchronously and stores their current states separately from templates. */
public final class ProcessEngine {
    private final Catalog catalog;
    private final Map<String, Instance> instances = new LinkedHashMap<>();
    private final Map<Transition, Conditions.Expression> conditions = new IdentityHashMap<>();
    private final Map<Transition, Conditions.Expression> afterConditions = new IdentityHashMap<>();

    public ProcessEngine(Catalog catalog) {
        this(catalog, new Conditions(catalog));
    }

    public ProcessEngine(Catalog catalog, Conditions interpreter) {
        this.catalog = catalog;
        for (Template template : list(catalog.configuration().processes())) {
            list(template.predicates()).forEach(interpreter::validate);
            for (Transition transition : list(template.transitions())) {
                if ((transition.action() == null) == (transition.onEvent() == null)
                        || (transition.onEvent() != null) != (transition.source() != null || !list(transition.sources()).isEmpty())
                        || (transition.source() != null && transition.sources() != null)
                        || (transition.onEvent() != null && transition.roles() != null)
                        || template.states().stream().noneMatch(state -> state.id().equals(transition.to()))) {
                    throw new IllegalArgumentException("Invalid transition: " + transition);
                }
                for (var emission : list(transition.emit())) {
                    if (emission.event() == null || emission.to() == null) {
                        throw new IllegalArgumentException("Invalid emission: " + emission);
                    }
                }
                afterConditions.put(transition, interpreter.compile(template, transition.afterCondition(), this::instance));
                conditions.put(transition, interpreter.compile(template, transition.condition(), this::instance));
            }
        }
    }

    public record Event(String event, String source, String recipient) {}
    public record Change(String parameter, Object before, Object after) {}
    public record Execution(List<Event> events, List<Change> changes) {}
    private record Match(Transition transition, ObjectState state, List<Change> changes) {}

    /** A scalar is shorthand for the only required input of an action. */
    public record Inputs(Object value, Map<String, Object> values) {
        static final Inputs EMPTY = new Inputs(null, Map.of());

        Map<String, Object> bind(List<String> fields, Map<String, Object> defaults) {
            var updates = new LinkedHashMap<>(defaults);
            if (!fields.containsAll(values.keySet())) {
                throw new IllegalArgumentException("Unexpected fields for action: " + values.keySet());
            }
            if (value != null) {
                var required = fields.size() == 1 ? fields : fields.stream().filter(id -> !defaults.containsKey(id)).toList();
                if (required.size() != 1) throw new IllegalArgumentException("Expected named values");
                updates.put(required.getFirst(), value);
            }
            for (String id : fields) {
                if (values.containsKey(id)) updates.put(id, values.get(id));
                if (!updates.containsKey(id)) throw new IllegalArgumentException("Missing value: " + id);
            }
            return updates;
        }
    }

    public Execution execute(String type, String userId, String objectId, String action) {
        return execute(type, userId, objectId, action, Inputs.EMPTY);
    }

    public Execution execute(String type, String userId, String objectId, String action, Inputs inputs) {
        User user = catalog.user(userId);
        var object = catalog.object(objectId);
        require(user != null, "Unknown user: " + userId);
        require(object != null, "Unknown object: " + objectId);

        Template template = catalog.template(object.classId());
        require(template != null, "No template for class: " + object.classId());

        if (type.equals("start")) {
            start(user, objectId, template);
            return new Execution(List.of(), List.of());
        }
        require("action".equals(type) && action != null, "Invalid action command");
        return act(user, objectId, action, template, inputs);
    }

    public Instance instance(String objectId) {
        return instances.get(objectId);
    }

    public List<Instance> instances() {
        return List.copyOf(instances.values());
    }

    private void start(User user, String objectId, Template template) {
        require(!instances.containsKey(objectId), "Process already started");
        require(hasRole(user, template.createRoles()), "Required role: " + list(template.createRoles()));

        State initialState = template.states().stream()
                .filter(State::initial)
                .findFirst()
                .orElseThrow();
        var instance = new Instance(objectId, template.process(), initialState.id(), null);
        instances.put(objectId, instance);
    }

    private Execution act(User user, String objectId, String action, Template template, Inputs inputs) {
        Instance current = instance(objectId);
        require(current != null, "Process not started");
        var fields = list(template.actions()).stream().filter(item -> action.equals(item.id()))
                .map(Action::write).findFirst().orElse(List.of());
        if (fields.isEmpty() && (inputs.value() != null || !inputs.values().isEmpty())) {
            throw new IllegalArgumentException("Unexpected value for action: " + action);
        }
        return transition(template, current, action, user, inputs, fields,
                candidate -> action.equals(candidate.action()));
    }

    public Execution deliver(Event event) {
        Instance current = instance(event.recipient());
        require(current != null, "Process not started");
        var recipient = catalog.object(current.object());
        return transition(catalog.template(recipient.classId()), current, event.event(), null, Inputs.EMPTY,
                List.of(), candidate -> event.event().equals(candidate.onEvent())
                        && candidate.senders().stream().anyMatch(link -> recipient.linked(link).contains(event.source())));
    }

    private Execution transition(Template template, Instance current, String trigger, User user, Inputs inputs,
                                 List<String> fields, Predicate<Transition> accepts) {
        State state = template.states().stream().filter(s -> s.id().equals(current.state())).findFirst().orElseThrow();
        require(!state.terminal(), "Process is completed");
        var candidates = list(template.transitions()).stream()
                .filter(t -> t.from().equals(current.state())).filter(accepts).toList();
        require(!candidates.isEmpty(), "No matching transition: " + trigger);

        List<Match> matches = new ArrayList<>();
        List<String> deniedRoles = null;
        boolean authorized = false;
        IllegalArgumentException invalidInput = null;
        for (Transition candidate : candidates) {
            if (user != null) {
                var roles = candidate.roles() == null ? list(state.roles()) : candidate.roles();
                if (!hasRole(user, roles)) {
                    deniedRoles = roles;
                    continue;
                }
                boolean writes = !fields.isEmpty() || !candidate.defaults().isEmpty();
                if (writes && template.updateRoles() != null && !hasRole(user, template.updateRoles())) {
                    deniedRoles = template.updateRoles();
                    continue;
                }
            }
            authorized = true;
            ObjectState staged = catalog.state(current.object());
            if (!conditions.get(candidate).evaluate(staged.original())) continue;
            // Alternatives may supply different defaults for the same action.
            Map<String, Object> updates;
            try {
                updates = inputs.bind(fields, candidate.defaults());
                staged.stage(updates, template.updateRoles() == null);
            } catch (IllegalArgumentException error) {
                invalidInput = error;
                continue;
            }
            if (!afterConditions.get(candidate).evaluate(staged.snapshot())) continue;
            matches.add(new Match(candidate, staged, changes(staged, updates)));
        }
        require(authorized, "Required role: " + deniedRoles);
        if (matches.isEmpty() && invalidInput != null) throw invalidInput;
        require(!matches.isEmpty(), "Transition condition is false");
        if (matches.size() > 1) throw new IllegalStateException("Ambiguous transition: " + trigger);

        String lastAction = user == null ? current.lastAction() : trigger;
        return applyTransition(current, lastAction, matches.getFirst());
    }

    private Execution applyTransition(Instance current, String lastAction, Match match) {
        var object = match.state().snapshot();
        List<Event> events = new ArrayList<>();
        for (var emission : list(match.transition().emit())) {
            var recipients = object.linked(emission.to());
            require(!recipients.isEmpty(), "No recipients for link: " + emission.to());
            for (String recipient : recipients) {
                events.add(new Event(emission.event(), object.id(), recipient));
            }
        }
        // No mutation until the transition is unique and every outgoing link has recipients.
        catalog.commit(match.state());
        instances.put(object.id(), new Instance(object.id(), current.template(), match.transition().to(), lastAction));
        return new Execution(List.copyOf(events), match.changes());
    }

    private static List<Change> changes(ObjectState staged, Map<String, Object> updates) {
        List<Change> result = new ArrayList<>();
        for (String id : updates.keySet()) {
            Object before = staged.original().values().get(id);
            Object after = staged.snapshot().values().get(id);
            boolean same = before instanceof Number n && after instanceof BigDecimal d
                    ? new BigDecimal(n.toString()).compareTo(d) == 0 : Objects.equals(before, after);
            if (!same) result.add(new Change(id, before, after));
        }
        return List.copyOf(result);
    }

    private static boolean hasRole(User user, List<String> allowedRoles) {
        return list(user.roles()).stream().anyMatch(list(allowedRoles)::contains);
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
