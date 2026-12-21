package ru.spbsetu.moipis.model;

import ru.spbsetu.moipis.model.Model.Configuration;
import ru.spbsetu.moipis.model.Model.DomainObject;
import ru.spbsetu.moipis.model.Model.ObjectClass;
import ru.spbsetu.moipis.model.Model.Parameter;
import ru.spbsetu.moipis.model.Model.State;
import ru.spbsetu.moipis.model.Model.Template;
import ru.spbsetu.moipis.model.Model.User;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Resolves the model at startup and keeps the current object snapshots.
 */
public final class Catalog {
    private static final Set<String> SCALAR_TYPES = Set.of("integer", "decimal", "string");

    private final Configuration configuration;
    private final Map<String, ObjectClass> classes;
    private final Map<String, User> users;
    private final Map<String, Map<String, Parameter>> resolvedParameters = new LinkedHashMap<>();
    private final Map<String, DomainObject> objects = new LinkedHashMap<>();
    private final Map<String, Template> templates = new LinkedHashMap<>();

    public Catalog(Configuration configuration) {
        this.configuration = configuration;
        this.classes = index(configuration.classes(), ObjectClass::id);
        this.users = index(configuration.users(), User::id);

        for (String classId : classes.keySet()) {
            resolveParameters(classId, new HashSet<>());
        }
        loadObjects(configuration.objects());
        bindCompositions();
        for (DomainObject object : objects.values()) {
            if (object.links() != null) {
                object.links().forEach((name, targets) -> {
                    if (targets == null || !objects.keySet().containsAll(targets)) {
                        throw new IllegalArgumentException("Invalid link: " + object.id() + "." + name);
                    }
                });
            }
        }
        loadTemplates(configuration.processes());
    }

    public Map<String, Parameter> parameters(String classId) {
        return resolvedParameters.get(classId);
    }

    public DomainObject object(String objectId) {
        return objects.get(objectId);
    }

    public User user(String userId) {
        return users.get(userId);
    }

    public Template template(String classId) {
        for (String id = classId; id != null && classes.containsKey(id); id = classes.get(id).parent()) {
            Template template = templates.get(id);
            if (template != null && (id.equals(classId) || template.includeSubclasses())) {
                return template;
            }
        }
        return null;
    }

    public ObjectState state(String objectId) {
        DomainObject object = objects.get(objectId);
        return new ObjectState(object, parameters(object.classId()));
    }

    public void commit(ObjectState state) {
        DomainObject previous = state.original();
        if (objects.get(previous.id()) != previous) {
            throw new IllegalStateException("Stale object: " + previous.id());
        }
        objects.put(previous.id(), state.snapshot());
    }

    public Collection<DomainObject> objects() {
        return Collections.unmodifiableCollection(objects.values());
    }

    public Configuration configuration() {
        return configuration;
    }

    public boolean isA(String actualClassId, String expectedClassId) {
        for (String classId = actualClassId; classId != null; classId = classes.get(classId).parent()) {
            if (classId.equals(expectedClassId)) {
                return true;
            }
        }
        return false;
    }

    private void loadObjects(List<DomainObject> initialObjects) {
        for (DomainObject object : list(initialObjects)) {
            if (!classes.containsKey(object.classId())) {
                throw new IllegalArgumentException("Unknown object class: " + object.classId());
            }
            Map<String, Object> values = new LinkedHashMap<>();
            for (Parameter parameter : parameters(object.classId()).values()) {
                values.put(parameter.id(), initialValue(object, parameter));
            }

            var loadedObject = new DomainObject(
                    object.id(), object.classId(), Collections.unmodifiableMap(values), object.links());
            if (objects.putIfAbsent(object.id(), loadedObject) != null) {
                throw new IllegalArgumentException("Duplicate object: " + object.id());
            }
        }
    }

    // Only owned parameters create process links. Ordinary associations remain directed.
    private void bindCompositions() {
        Map<String, String> owners = new LinkedHashMap<>();
        Map<String, String> reverse = new LinkedHashMap<>();
        for (DomainObject object : objects.values()) {
            for (Parameter parameter : parameters(object.classId()).values()) {
                if (!parameter.owned()) continue;
                var ids = (List<?>) object.values().get(parameter.id());
                for (Object id : ids) {
                    if (!(id instanceof String child) || !objects.containsKey(child)
                            || !isA(objects.get(child).classId(), parameter.type())) {
                        throw new IllegalArgumentException("Invalid member of " + object.id() + "." + parameter.id() + ": " + id);
                    }
                    reverse.put(child, parameter.reverse() == null ? "owner" : parameter.reverse());
                    if (owners.putIfAbsent(child, object.id()) != null) {
                        throw new IllegalArgumentException("Repeated owned member: " + child);
                    }
                }
            }
        }
        checkOwnershipCycles(owners);
        objects.replaceAll((id, object) -> {
            Map<String, List<String>> links = new LinkedHashMap<>();
            if (object.links() != null) links.putAll(object.links());
            for (Parameter parameter : parameters(object.classId()).values()) {
                if (parameter.owned()) {
                    List<?> ids = (List<?>) object.values().get(parameter.id());
                    addLink(links, parameter.id(), ids.stream().map(String.class::cast).toList());
                }
            }
            if (owners.containsKey(id)) addLink(links, reverse.get(id), List.of(owners.get(id)));
            return links.isEmpty() ? object : new DomainObject(id, object.classId(), object.values(),
                    Collections.unmodifiableMap(links));
        });
    }

    private static void checkOwnershipCycles(Map<String, String> owners) {
        Set<String> checked = new HashSet<>();
        for (String child : owners.keySet()) {
            Set<String> path = new HashSet<>();
            for (String id = child; id != null && !checked.contains(id); id = owners.get(id)) {
                if (!path.add(id)) throw new IllegalArgumentException("Ownership cycle: " + id);
            }
            checked.addAll(path);
        }
    }

    private static void addLink(Map<String, List<String>> links, String name, List<String> targets) {
        if (links.containsKey(name)) throw new IllegalArgumentException("Duplicate composition link: " + name);
        links.put(name, targets);
    }

    private Object initialValue(DomainObject object, Parameter parameter) {
        // containsKey distinguishes an explicit null from an omitted value.
        boolean explicitlySet = object.values() != null && object.values().containsKey(parameter.id());
        Object value = explicitlySet ? object.values().get(parameter.id()) : parameter.defaultValue();

        if (isComposition(parameter) && value == null) {
            return List.of();
        }
        if (parameter.owned()) {
            if (!(value instanceof List<?> ids) || ids.stream().anyMatch(java.util.Objects::isNull)) {
                throw new IllegalArgumentException("Expected member list: " + object.id() + "." + parameter.id());
            }
            return List.copyOf(ids);
        }
        return value;
    }

    private void validateWrites(Template template, String classId) {
        var parameters = parameters(classId);
        for (var action : index(template.actions(), Model.Action::id).values()) {
            if (new HashSet<>(action.write()).size() != action.write().size()) {
                throw new IllegalArgumentException("Duplicate write target: " + action.id());
            }
            for (String id : action.write()) {
                ObjectState.requireWritable(parameters.get(id), id, template.updateRoles() == null);
            }
        }
        for (var transition : list(template.transitions())) {
            if (transition.set() == null) continue;
            transition.set().forEach((id, value) -> {
                Parameter parameter = parameters.get(id);
                ObjectState.requireWritable(parameter, id, false);
                ObjectState.typedValue(parameter, value);
            });
        }
    }

    private void loadTemplates(List<Template> processTemplates) {
        for (Template template : list(processTemplates)) {
            if (!classes.containsKey(template.classId())) {
                throw new IllegalArgumentException("Unknown class: " + template.classId());
            }
            if (templates.putIfAbsent(template.classId(), template) != null) {
                throw new IllegalArgumentException("Multiple templates for class: " + template.classId());
            }
            long initialStateCount = list(template.states()).stream().filter(State::initial).count();
            if (initialStateCount != 1) {
                throw new IllegalArgumentException("Exactly one initial state required: " + template.process());
            }
        }
        for (String id : classes.keySet()) {
            Template template = template(id);
            if (template != null) validateWrites(template, id);
        }
    }

    private Map<String, Parameter> resolveParameters(String classId, Set<String> visiting) {
        if (resolvedParameters.containsKey(classId)) {
            return resolvedParameters.get(classId);
        }

        ObjectClass objectClass = classes.get(classId);
        if (objectClass == null || !visiting.add(classId)) {
            throw new IllegalArgumentException("Unknown or cyclic parent: " + classId);
        }

        Map<String, Parameter> parameters = new LinkedHashMap<>();
        if (objectClass.parent() != null) {
            parameters.putAll(resolveParameters(objectClass.parent(), visiting));
        }
        for (Parameter parameter : list(objectClass.parameters())) {
            if (parameter.reverse() != null && (!parameter.owned() || parameter.reverse().isBlank())) {
                throw new IllegalArgumentException("Invalid reverse link: " + parameter.id());
            }
            if (parameter.owned() && (!isComposition(parameter) || !classes.containsKey(parameter.type())
                    || "owner".equals(parameter.id()))) {
                throw new IllegalArgumentException("Invalid owned parameter: " + parameter.id());
            }
            Parameter inherited = parameters.get(parameter.id());
            if (inherited != null && !inherited.type().equals(parameter.type())) {
                throw new IllegalArgumentException("Cannot change inherited type: " + parameter.id());
            }
            parameters.put(parameter.id(), parameter);
        }

        visiting.remove(classId);
        Map<String, Parameter> result = Collections.unmodifiableMap(parameters);
        resolvedParameters.put(classId, result);
        return result;
    }

    public static boolean isComposition(Parameter parameter) {
        return !SCALAR_TYPES.contains(parameter.type());
    }

    public static <T> List<T> list(List<T> values) {
        return values == null ? List.of() : values;
    }

    public static <T> Map<String, T> index(List<T> items, Function<T, String> identifier) {
        Map<String, T> result = new LinkedHashMap<>();
        for (T item : list(items)) {
            String id = identifier.apply(item);
            if (result.putIfAbsent(id, item) != null) {
                throw new IllegalArgumentException("Duplicate identifier: " + id);
            }
        }
        return Collections.unmodifiableMap(result);
    }
}
