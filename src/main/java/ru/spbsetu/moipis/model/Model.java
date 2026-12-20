package ru.spbsetu.moipis.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Configuration data only; domain names never enter the execution code.
 */
public final class Model {
    private Model() {
    }

    public record Configuration(
            List<ObjectClass> classes,
            List<DomainObject> objects,
            List<Role> roles,
            List<User> users,
            List<Template> processes
    ) {
    }

    public record ObjectClass(
            String id,
            String title,
            String parent,
            List<Parameter> parameters
    ) {
    }

    /**
     * {@code writable} marks a technical measurement that commands and transitions may change,
     * {@code unique} marks a strict composition member, {@code reverse} names a relation that is
     * generated from the member back to its owner.
     */
    public record Parameter(
            String id,
            String title,
            String type,
            BigDecimal min,
            BigDecimal max,
            @JsonProperty("default") Object defaultValue,
            @JsonProperty("quantity_min") Integer quantityMin,
            @JsonProperty("quantity_max") Integer quantityMax,
            @JsonProperty("writable") boolean writable,
            @JsonProperty("unique") boolean unique,
            String reverse
    ) {
    }

    public record DomainObject(
            String id,
            @JsonProperty("class") String classId,
            Map<String, Object> values,
            Map<String, List<String>> links
    ) {
        /**
         * Resolves a named relation; a composition parameter with the same name is an equivalent
         * source of members, so predicates need no special syntax for strict composition.
         */
        public List<String> linked(String name) {
            if (links != null && links.get(name) != null) {
                return links.get(name);
            }
            if (values != null && values.get(name) instanceof List<?> members) {
                return members.stream().map(String::valueOf).toList();
            }
            return List.of();
        }
    }

    public record Role(String id, String title) {
    }

    public record User(String id, String name, List<String> roles) {
    }

    public record Template(
            String process,
            String title,
            @JsonProperty("class") String classId,
            @JsonProperty("create_roles") List<String> createRoles,
            @JsonProperty("update_roles") List<String> updateRoles,
            @JsonProperty("inherit") boolean inherit,
            List<Action> actions,
            List<Predicate> predicates,
            List<State> states,
            List<Transition> transitions
    ) {
        /** Keeps the 3.1.2 shape available for programmatic fixtures. */
        public Template(String process, String title, String classId, List<String> createRoles,
                        List<Action> actions, List<Predicate> predicates,
                        List<State> states, List<Transition> transitions) {
            this(process, title, classId, createRoles, null, false, actions, predicates, states, transitions);
        }
    }

    public record Action(String id, String title) {
    }

    public record State(
            String id,
            String title,
            boolean initial,
            @JsonProperty("final") boolean terminal,
            List<String> roles
    ) {
    }

    public record Predicate(
            String id,
            String parameter,
            String operator,
            Object value,
            String aggregate,
            @JsonProperty("class") String classId,
            String process,
            String field
    ) {
        public Predicate(String id, String parameter, String operator, Object value, String aggregate, String classId) {
            this(id, parameter, operator, value, aggregate, classId, null, null);
        }
    }

    public record Emission(String event, String to) {}

    /**
     * A handler is matched either by {@code action} or by {@code on_event} plus the relations that
     * admit the sender ({@code source} or {@code sources}).
     */
    public record Transition(
            String from,
            String action,
            String to,
            List<List<String>> condition,
            @JsonProperty("on_event") String onEvent,
            String source,
            List<String> sources,
            List<String> roles,
            Map<String, Object> set,
            List<Emission> emit
    ) {
        /** Keeps the 3.1.2 shape available for programmatic fixtures. */
        public Transition(String from, String action, String to, List<List<String>> condition,
                          String onEvent, String source, List<Emission> emit) {
            this(from, action, to, condition, onEvent, source, null, null, null, emit);
        }

        public List<String> allowedSenders() {
            if (sources != null) {
                return sources;
            }
            return source == null ? List.of() : List.of(source);
        }
    }

    /**
     * A process run holds identifiers and state, never a copy of its template.
     */
    public record Instance(String object, String template, String state, @JsonProperty("last_action") String lastAction) {
    }
}
