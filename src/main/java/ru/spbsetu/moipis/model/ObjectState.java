package ru.spbsetu.moipis.model;

import ru.spbsetu.moipis.model.Model.DomainObject;
import ru.spbsetu.moipis.model.Model.Parameter;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** A candidate snapshot for one transition. The catalog only commits the selected candidate. */
public final class ObjectState {
    private final DomainObject original;
    private final Map<String, Parameter> parameters;
    private DomainObject snapshot;

    ObjectState(DomainObject original, Map<String, Parameter> parameters) {
        this.original = original;
        this.parameters = parameters;
        this.snapshot = original;
    }

    public DomainObject original() {
        return original;
    }

    public DomainObject snapshot() {
        return snapshot;
    }

    public void stage(Map<String, Object> updates, boolean legacy) {
        if (updates.isEmpty()) return;
        var values = new LinkedHashMap<>(original.values());
        updates.forEach((name, value) -> {
            Parameter parameter = parameters.get(name);
            requireWritable(parameter, name, legacy);
            values.put(name, typedValue(parameter, value));
        });
        snapshot = new DomainObject(original.id(), original.classId(),
                Collections.unmodifiableMap(values), original.links());
    }

    static void requireWritable(Parameter parameter, String name, boolean legacy) {
        if (parameter == null || Catalog.isComposition(parameter)) {
            throw new IllegalArgumentException("Unknown or composite parameter: " + name);
        }
        // Older models opted into numeric updates through action.write alone.
        boolean oldNumeric = legacy && parameter.writable() == null && !"string".equals(parameter.type());
        if (!oldNumeric && !Boolean.TRUE.equals(parameter.writable())) {
            throw new IllegalArgumentException("Read-only parameter: " + name);
        }
    }

    static Object typedValue(Parameter parameter, Object value) {
        if ("string".equals(parameter.type())) {
            if (value instanceof String text && !text.isBlank()) return text;
            throw new IllegalArgumentException("Expected non-empty string: " + parameter.id());
        }
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("Expected number: " + parameter.id());
        }
        var decimal = new BigDecimal(number.toString());
        if ("integer".equals(parameter.type()) && decimal.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("Expected integer: " + parameter.id());
        }
        return decimal;
    }
}
