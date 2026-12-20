package ru.spbsetu.moipis.model;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ru.spbsetu.moipis.model.Model.DomainObject;

/**
 * Live values and relations of one domain object. Created by {@link Catalog} from configuration and
 * mutated only through commands or transition side effects, so the configuration itself stays
 * immutable reference data.
 */
public final class ObjectState {
    private final String id;
    private final String classId;
    private final Map<String, Object> values = new LinkedHashMap<>();
    private final Map<String, List<String>> links = new LinkedHashMap<>();

    ObjectState(String id, String classId) {
        this.id = id;
        this.classId = classId;
    }

    public String id() {
        return id;
    }

    public String classId() {
        return classId;
    }

    public Object value(String parameterId) {
        return values.get(parameterId);
    }

    /** Writes a measurement; called by the engine after validating the parameter. */
    public void put(String parameterId, Object value) {
        values.put(parameterId, value);
    }

    /** Immutable copy used for conditions and for API responses. */
    public DomainObject snapshot() {
        return snapshot(Map.of());
    }

    /**
     * Copy with hypothetical values on top of the live ones. Conditions are evaluated on such a
     * snapshot, so a step that rewrites a measurement is checked against the value it would write,
     * not against the value it is about to replace.
     */
    public DomainObject snapshot(Map<String, Object> overrides) {
        Map<String, Object> merged = new LinkedHashMap<>(values);
        merged.putAll(overrides);
        return new Model.DomainObject(id, classId,
                Collections.unmodifiableMap(merged),
                snapshotLinks());
    }

    private Map<String, List<String>> snapshotLinks() {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        links.forEach((name, targets) -> copy.put(name, List.copyOf(targets)));
        return Collections.unmodifiableMap(copy);
    }

    public List<String> links(String name) {
        return List.copyOf(links.getOrDefault(name, List.of()));
    }

    public Map<String, List<String>> links() {
        return snapshotLinks();
    }

    void addLink(String name, Collection<String> targets) {
        List<String> current = links.computeIfAbsent(name, key -> new ArrayList<>());
        for (String target : targets) {
            if (!current.contains(target)) {
                current.add(target);
            }
        }
    }

    void declareLink(String name, List<String> targets) {
        links.put(name, new ArrayList<>(targets));
    }

    /** Objects that this object points at by a named relation or by a composition parameter. */
    public List<String> members(String name) {
        List<String> relation = links.get(name);
        if (relation != null) {
            return List.copyOf(relation);
        }
        return values.get(name) instanceof List<?> members
                ? members.stream().map(String::valueOf).toList()
                : List.of();
    }
}
