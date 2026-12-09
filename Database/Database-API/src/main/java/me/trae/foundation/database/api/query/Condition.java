package me.trae.foundation.database.api.query;

import lombok.AccessLevel;
import lombok.Getter;
import me.trae.foundation.database.api.codec.JsonCodec;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.NullNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Getter
public final class Condition<Value> {

    private static final Set<Class<?>> RANGE_TYPES = Set.of(Byte.class, byte.class, Short.class, short.class, Integer.class, int.class, Long.class, long.class, Float.class, float.class, Double.class, double.class, BigInteger.class, BigDecimal.class, Instant.class, LocalDate.class, LocalTime.class, LocalDateTime.class, OffsetDateTime.class, String.class);
    private static final Pattern ARRAY_INDEX = Pattern.compile("\\s*([+-]?0*[0-9]{1,10})");

    private final Operator operator;

    @Getter(AccessLevel.NONE)
    private final List<Object> operands, jsonOperands;

    private final Class<?> fieldType;

    private final List<String> path;

    private Condition(final Operator operator, final List<Object> operands, final Class<?> fieldType, final List<String> path) {
        this.operator = operator;
        this.operands = operands;
        this.jsonOperands = fieldType == null ? Collections.emptyList() : operands.stream().map(operand -> requireJsonScalar(operand, fieldType)).toList();
        this.fieldType = fieldType;
        this.path = path;
    }

    public static <Value> Condition<Value> equalTo(final Value value) {
        return of(Operator.EQUAL, requireValue(value));
    }

    public static <Value> Condition<Value> notEqualTo(final Value value) {
        return of(Operator.NOT_EQUAL, requireValue(value));
    }

    public static <Value extends Comparable<? super Value>> Condition<Value> greaterThan(final Value value) {
        return of(Operator.GREATER, requireValue(value));
    }

    public static <Value extends Comparable<? super Value>> Condition<Value> greaterThanOrEqualTo(final Value value) {
        return of(Operator.GREATER_OR_EQUAL, requireValue(value));
    }

    public static <Value extends Comparable<? super Value>> Condition<Value> lessThan(final Value value) {
        return of(Operator.LESS, requireValue(value));
    }

    public static <Value extends Comparable<? super Value>> Condition<Value> lessThanOrEqualTo(final Value value) {
        return of(Operator.LESS_OR_EQUAL, requireValue(value));
    }

    public static <Value extends Comparable<? super Value>> Condition<Value> between(final Value minimum, final Value maximum) {
        requireValue(minimum);
        requireValue(maximum);

        if (compare(minimum, maximum) > 0) {
            throw new IllegalArgumentException("The lower bound exceeds the upper bound");
        }

        return of(Operator.BETWEEN, minimum, maximum);
    }

    public static <Value> Condition<Value> in(final Collection<? extends Value> values) {
        return from(Operator.IN, requireValue(values));
    }

    public static <Value> Condition<Value> notIn(final Collection<? extends Value> values) {
        return from(Operator.NOT_IN, requireValue(values));
    }

    public static <Value> Condition<Value> isNull() {
        return of(Operator.IS_NULL);
    }

    public static <Value> Condition<Value> isNotNull() {
        return of(Operator.IS_NOT_NULL);
    }

    public static Condition<String> contains(final String value) {
        return of(Operator.CONTAINS, requireValue(value));
    }

    public static Condition<String> startsWith(final String value) {
        return of(Operator.STARTS_WITH, requireValue(value));
    }

    public static Condition<String> endsWith(final String value) {
        return of(Operator.ENDS_WITH, requireValue(value));
    }

    public static <Element, Values extends Collection<Element>> Condition<Values> containsElement(final Element element) {
        return of(Operator.CONTAINS_ELEMENT, element);
    }

    public static <Element, Values extends Collection<Element>> Condition<Values> containsAll(final Collection<? extends Element> elements) {
        return from(Operator.CONTAINS_ALL, requireValue(elements));
    }

    public static <Element, Values extends Collection<Element>> Condition<Values> containsAny(final Collection<? extends Element> elements) {
        return from(Operator.CONTAINS_ANY, requireValue(elements));
    }

    public static <Value> Condition<Value> isEmpty() {
        return of(Operator.IS_EMPTY);
    }

    public static <Value> Condition<Value> isNotEmpty() {
        return of(Operator.IS_NOT_EMPTY);
    }

    public static <Key, Values extends Map<Key, ?>> Condition<Values> containsKey(final Key key) {
        return of(Operator.CONTAINS_KEY, key);
    }

    public static <Element, Values extends Map<?, Element>> Condition<Values> containsValue(final Element value) {
        return of(Operator.CONTAINS_VALUE, value);
    }

    public static <Key, Element, Values extends Map<Key, Element>> Condition<Values> containsEntry(final Key key, final Element value) {
        return of(Operator.CONTAINS_ENTRY, key, value);
    }

    public static <Value, FieldValue> Condition<Value> field(final Class<FieldValue> fieldType, final Condition<FieldValue> condition, final String... path) {
        if (fieldType == null || condition == null || condition.fieldType != null || path == null || path.length == 0 || Arrays.stream(path).anyMatch(part -> part == null || part.isEmpty() || part.indexOf('\0') >= 0)) {
            throw new IllegalArgumentException("A JSON field requires a scalar type, a condition and a nonempty path");
        }

        final Class<?> boxed = boxed(fieldType);

        if (!supportsSort(boxed)) {
            throw new IllegalArgumentException("Unsupported JSON field type %s".formatted(fieldType.getTypeName()));
        }

        if (condition.operator.isRange() && !Number.class.isAssignableFrom(boxed) && boxed != String.class) {
            throw new IllegalArgumentException("JSON field ordering requires a number or string");
        }

        condition.validateScalar(boxed);

        for (final Object operand : condition.operands) {
            if ((operand instanceof final Double number && !Double.isFinite(number)) || (operand instanceof final Float fraction && !Float.isFinite(fraction))) {
                throw new IllegalArgumentException("JSON number operands must be finite");
            }
        }

        return new Condition<>(condition.operator, condition.operands, boxed, List.of(path));
    }

    public List<Object> getOperands() {
        return snapshotOperands(this.operands);
    }

    public void validate(final Property<?, ?> property) {
        final Class<?> type = property.getValueType();

        if (this.fieldType != null) {
            if (supportsSort(property.getStoredType()) || property.getStoredType() == byte[].class) {
                throw new IllegalArgumentException("A JSON path requires a structured stored property");
            }

            return;
        }

        if (this.operator == Operator.IS_NULL || this.operator == Operator.IS_NOT_NULL) {
            return;
        }

        final Class<?> elementType = property.getElementType();
        final Class<?> keyType = property.getKeyType();
        final Class<?> mapValueType = property.getMapValueType();

        switch (this.operator) {
            case CONTAINS_ELEMENT, CONTAINS_ALL, CONTAINS_ANY -> {
                requireMetadata(elementType, property);
                this.operands.forEach(operand -> checkType(elementType, operand));
            }

            case CONTAINS_KEY, CONTAINS_VALUE, CONTAINS_ENTRY -> {
                requireMetadata(keyType, property);

                if (this.operator != Operator.CONTAINS_VALUE) {
                    checkType(keyType, this.operands.getFirst());
                }

                if (this.operator != Operator.CONTAINS_KEY) {
                    checkType(mapValueType, this.operands.getLast());
                }
            }

            case IS_EMPTY, IS_NOT_EMPTY -> requireMetadata(elementType == null ? keyType : elementType, property);

            case EQUAL, NOT_EQUAL, IN, NOT_IN -> {
                if (this.operator == Operator.IN || this.operator == Operator.NOT_IN) {
                    final Class<?> storedType = property.getStoredType();

                    if (!supportsSort(storedType) && storedType != byte[].class && storedType != Character.class) {
                        throw new IllegalArgumentException("IN and NOT IN require a scalar property");
                    }
                }

                this.validateScalar(type);

                for (final Object operand : this.operands) {
                    if (elementType != null) {
                        final Collection<?> elements = Collection.class.cast(operand);

                        elements.forEach(element -> checkType(elementType, element));
                    }

                    if (keyType != null) {
                        final Map<?, ?> map = Map.class.cast(operand);

                        map.forEach((key, value) -> {
                            checkType(keyType, key);
                            checkType(mapValueType, value);
                        });
                    }
                }
            }

            default -> {
                if (property.getValueConverter() != null) {
                    throw new IllegalArgumentException("Ordering and string matching require an unconverted property");
                }

                this.validateScalar(type);
            }
        }
    }

    public <E extends Entity> boolean matches(final Property<E, ?> property, final E entity) {
        return this.fieldType == null ? this.matchesValue(property, property.get(entity), this.operands) : this.matchesPath(this.json(property, entity));
    }

    static void validateSort(final Property<?, ?> property) {
        if (property.getValueConverter() != null || !supportsSort(property.getValueType())) {
            throw new IllegalArgumentException("Property %s cannot be sorted".formatted(property.getFieldName()));
        }
    }

    @SuppressWarnings("unchecked")
    static int compare(final Object first, final Object second) {
        return switch (first) {
            case final UUID uuid -> {
                final UUID other = UUID.class.cast(second);
                final int high = Long.compareUnsigned(uuid.getMostSignificantBits(), other.getMostSignificantBits());

                yield high == 0 ? Long.compareUnsigned(uuid.getLeastSignificantBits(), other.getLeastSignificantBits()) : high;
            }
            case final OffsetDateTime dateTime -> dateTime.toInstant().compareTo(OffsetDateTime.class.cast(second).toInstant());
            case final Enum<?> enumValue -> compare(enumValue.name(), Enum.class.cast(second).name());
            case final String string -> compareStrings(string, String.class.cast(second));
            case final Double number when number == 0.0D && Double.class.cast(second) == 0.0D -> 0;
            case final Float number when number == 0.0F && Float.class.cast(second) == 0.0F -> 0;
            default -> ((Comparable<Object>) first).compareTo(second);
        };
    }

    <E extends Entity> JsonNode json(final Property<E, ?> property, final E entity) {
        final Object stored = convert(property, property.get(entity));

        return stored == null ? NullNode.getInstance() : JsonCodec.tree(property, stored);
    }

    boolean matchesPath(final JsonNode root) {
        JsonNode node = root;

        for (final String segment : this.path) {
            node = node.isArray() ? arrayElement(node, segment) : node.get(segment);
            if (node == null) {
                return false;
            }
        }

        if (this.operator == Operator.IS_NULL || this.operator == Operator.IS_NOT_NULL) {
            return node.isNull() == (this.operator == Operator.IS_NULL);
        }

        final Object value = jsonScalar(node, this.fieldType);

        return value != null && this.matchesValue(null, value, this.jsonOperands);
    }

    private boolean matchesValue(final Property<?, ?> property, final Object value, final List<Object> values) {
        if (this.operator == Operator.IS_NULL || this.operator == Operator.IS_NOT_NULL) {
            return (value == null) == (this.operator == Operator.IS_NULL);
        }

        if (value == null) {
            return false;
        }

        return switch (this.operator) {
            case EQUAL, NOT_EQUAL, IN, NOT_IN -> this.matchesComparison(property, value, values);
            case GREATER -> compare(value, values.getFirst()) > 0;
            case GREATER_OR_EQUAL -> compare(value, values.getFirst()) >= 0;
            case LESS -> compare(value, values.getFirst()) < 0;
            case LESS_OR_EQUAL -> compare(value, values.getFirst()) <= 0;
            case BETWEEN -> compare(value, values.getFirst()) >= 0 && compare(value, values.getLast()) <= 0;
            case CONTAINS -> String.class.cast(value).contains(String.class.cast(values.getFirst()));
            case STARTS_WITH -> String.class.cast(value).startsWith(String.class.cast(values.getFirst()));
            case ENDS_WITH -> String.class.cast(value).endsWith(String.class.cast(values.getFirst()));
            case CONTAINS_ELEMENT -> contains(Collection.class.cast(value), values.getFirst());
            case CONTAINS_ALL -> values.stream().allMatch(operand -> contains(Collection.class.cast(value), operand));
            case CONTAINS_ANY -> values.stream().anyMatch(operand -> contains(Collection.class.cast(value), operand));
            case CONTAINS_KEY -> contains(Map.class.cast(value).keySet(), values.getFirst());
            case CONTAINS_VALUE -> contains(Map.class.cast(value).values(), values.getFirst());
            case CONTAINS_ENTRY -> this.matchesEntry(Map.class.cast(value));
            case IS_EMPTY -> isEmpty(value);
            case IS_NOT_EMPTY -> !isEmpty(value);
            case IS_NULL, IS_NOT_NULL -> throw new IllegalStateException();
        };
    }

    private static JsonNode arrayElement(final JsonNode array, final String segment) {
        final Matcher match = ARRAY_INDEX.matcher(segment);

        if (!match.matches()) {
            return null;
        }

        final long position = Long.parseLong(segment, match.start(1), match.end(1), 10);
        final long index = position < 0L ? array.size() + position : position;

        return index >= 0L && index < array.size() ? array.get((int) index) : null;
    }

    private static Object jsonScalar(final JsonNode node, final Class<?> type) {
        if (Number.class.isAssignableFrom(type)) {
            return node.isNumber() ? node.decimalValue() : null;
        }

        if (type == Boolean.class) {
            return node.isBoolean() ? node.booleanValue() : null;
        }

        return node.isString() ? node.stringValue() : null;
    }

    private static Object requireJsonScalar(final Object operand, final Class<?> type) {
        final Object scalar = jsonScalar(JsonCodec.tree(operand), type);
        if (scalar == null) {
            throw new IllegalArgumentException("JSON operand does not encode as the declared scalar type %s".formatted(type.getName()));
        }

        return scalar;
    }


    private static <Value> Condition<Value> of(final Operator operator, final Object... operands) {
        return from(operator, Arrays.asList(operands));
    }

    private static <Value> Condition<Value> from(final Operator operator, final Collection<?> operands) {
        return new Condition<>(operator, snapshotOperands(operands), null, Collections.emptyList());
    }

    private static <Value> Value requireValue(final Value value) {
        if (value == null) {
            throw new IllegalArgumentException("This condition requires a non-null operand");
        }

        return value;
    }

    private static boolean supportsRange(final Class<?> type) {
        return RANGE_TYPES.contains(type);
    }

    private static boolean supportsSort(final Class<?> type) {
        return supportsRange(type) || type == UUID.class || type == Boolean.class || type == boolean.class || type.isEnum();
    }

    private void validateScalar(final Class<?> type) {
        switch (this.operator) {
            case IS_NULL, IS_NOT_NULL -> {
                return;
            }
            case CONTAINS, STARTS_WITH, ENDS_WITH -> {
                if (type != String.class || this.operands.getFirst() == null) {
                    throw new IllegalArgumentException("String matching requires a String and a non-null operand");
                }
            }
            case EQUAL, NOT_EQUAL, IN, NOT_IN -> this.operands.forEach(Condition::requireValue);
            default -> {
                if (!this.operator.isRange() || !supportsRange(type)) {
                    throw new IllegalArgumentException("Unsupported condition %s for %s".formatted(this.operator, type.getTypeName()));
                }
            }
        }

        this.operands.forEach(operand -> checkType(type, operand));
    }

    private static void requireMetadata(final Class<?> type, final Property<?, ?> property) {
        if (type == null) {
            throw new IllegalArgumentException("Condition on %s requires typed collection metadata".formatted(property.getFieldName()));
        }
    }

    private static void checkType(final Class<?> type, final Object value) {
        if (value == null) {
            return;
        }

        final Class<?> boxed = boxed(type);

        if (!boxed.isInstance(value)) {
            throw new IllegalArgumentException("Expected a condition operand of type %s".formatted(boxed.getTypeName()));
        }
    }

    private static Class<?> boxed(final Class<?> type) {
        return MethodType.methodType(type).wrap().returnType();
    }

    private boolean matchesComparison(final Property<?, ?> property, final Object value, final List<Object> operands) {
        final Object stored = convert(property, value);

        if (stored == null) {
            return false;
        }

        final boolean included = operands.stream().anyMatch(operand -> {
            final Object encoded = convert(property, operand);
            if (encoded == null) {
                throw new IllegalArgumentException("A non-null query operand encoded as null for %s".formatted(property.getFieldName()));
            }

            return equal(stored, encoded);
        });

        return (this.operator == Operator.EQUAL || this.operator == Operator.IN) == included;
    }

    private boolean matchesEntry(final Map<?, ?> map) {
        return map.entrySet().stream().anyMatch(entry -> equal(entry.getKey(), this.operands.getFirst()) && equal(entry.getValue(), this.operands.getLast()));
    }

    private static <Value> Object convert(final Property<?, Value> property, final Object value) {
        if (property == null) {
            return value;
        }

        final ValueConverter<Value, ?> converter = property.getValueConverter();

        return converter == null || value == null ? value : converter.serialize(property.getValueType().cast(value));
    }

    private static boolean isEmpty(final Object value) {
        return value instanceof final Map<?, ?> map ? map.isEmpty() : Collection.class.cast(value).isEmpty();
    }

    private static boolean contains(final Collection<?> values, final Object operand) {
        return values.stream().anyMatch(value -> equal(value, operand));
    }

    private static boolean equal(final Object first, final Object second) {
        if (first == null || second == null) {
            return first == second;
        }

        return switch (first) {
            case final BigDecimal number when second instanceof final BigDecimal other -> number.compareTo(other) == 0;
            case final OffsetDateTime dateTime when second instanceof final OffsetDateTime other -> dateTime.isEqual(other);
            case final Double number when second instanceof final Double other -> compare(number, other) == 0;
            case final Float number when second instanceof final Float other -> compare(number, other) == 0;
            case final List<?> list when second instanceof final List<?> other -> equalLists(list, other);
            case final Set<?> set when second instanceof final Set<?> other -> set.stream().allMatch(value -> contains(other, value)) && other.stream().allMatch(value -> contains(set, value));
            case final Map<?, ?> map when second instanceof final Map<?, ?> other -> equalMaps(map, other);
            default -> Objects.deepEquals(first, second);
        };
    }

    private static boolean equalLists(final List<?> first, final List<?> second) {
        if (first.size() != second.size()) {
            return false;
        }

        final Iterator<?> iterator = second.iterator();

        for (final Object element : first) {
            if (!equal(element, iterator.next())) {
                return false;
            }
        }

        return true;
    }

    private static boolean equalMaps(final Map<?, ?> first, final Map<?, ?> second) {
        if (first.size() != second.size()) {
            return false;
        }

        final List<Map.Entry<?, ?>> remaining = new ArrayList<>(second.entrySet());

        for (final Map.Entry<?, ?> entry : first.entrySet()) {
            final Iterator<Map.Entry<?, ?>> candidates = remaining.iterator();
            boolean matched = false;

            while (candidates.hasNext()) {
                final Map.Entry<?, ?> candidate = candidates.next();

                if (equal(entry.getKey(), candidate.getKey()) && equal(entry.getValue(), candidate.getValue())) {
                    candidates.remove();
                    matched = true;

                    break;
                }
            }

            if (!matched) {
                return false;
            }
        }

        return true;
    }

    private static int compareStrings(final String first, final String second) {
        final int length = Math.min(first.length(), second.length());

        for (int index = 0; index < length; ) {
            final int left = first.codePointAt(index);
            final int right = second.codePointAt(index);

            if (left != right) {
                return Integer.compare(left, right);
            }

            index += Character.charCount(left);
        }

        return Integer.compare(first.length(), second.length());
    }

    private static List<Object> snapshotOperands(final Collection<?> values) {
        final List<Object> copy = new ArrayList<>(values.size());

        values.forEach(value -> copy.add(snapshot(value)));

        return Collections.unmodifiableList(copy);
    }

    private static Object snapshot(final Object value) {
        if (value == null || supportsSort(value.getClass()) || value instanceof Character || value instanceof Enum<?>) {
            return value;
        }

        if (value instanceof final List<?> list) {
            return new ArrayList<>(snapshotOperands(list));
        }

        if (value instanceof final Set<?> set) {
            return new LinkedHashSet<>(snapshotOperands(set));
        }

        if (value instanceof final Map<?, ?> map) {
            final LinkedHashMap<Object, Object> copy = new LinkedHashMap<>();

            map.forEach((key, element) -> copy.put(snapshot(key), snapshot(element)));

            return copy;
        }

        final Class<?> type = value.getClass();

        if (type.isArray()) {
            final int length = Array.getLength(value);
            final Object copy = Array.newInstance(type.getComponentType(), length);

            for (int index = 0; index < length; index++) {
                Array.set(copy, index, snapshot(Array.get(value, index)));
            }

            return copy;
        }

        if (type.isRecord()) {
            return snapshotRecord(value, type);
        }

        if (value instanceof Serializable) {
            try (final ByteArrayOutputStream bytes = new ByteArrayOutputStream(); final ObjectOutputStream output = new ObjectOutputStream(bytes)) {
                output.writeObject(value);

                try (final ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                    return input.readObject();
                }
            } catch (final IOException | ClassNotFoundException exception) {
                throw new IllegalArgumentException("Cannot copy condition operand of type %s".formatted(type.getTypeName()), exception);
            }
        }

        throw new IllegalArgumentException("Condition operands must have a supported copy representation, received %s".formatted(type.getTypeName()));
    }

    private static Object snapshotRecord(final Object value, final Class<?> type) {
        final RecordComponent[] components = type.getRecordComponents();
        final Class<?>[] types = new Class<?>[components.length];
        final Object[] values = new Object[components.length];

        try {
            for (int index = 0; index < components.length; index++) {
                final RecordComponent component = components[index];
                final Method accessor = component.getAccessor();

                accessor.setAccessible(true);

                types[index] = component.getType();
                values[index] = snapshot(accessor.invoke(value));
            }

            final Constructor<?> constructor = type.getDeclaredConstructor(types);

            constructor.setAccessible(true);

            return constructor.newInstance(values);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalArgumentException("Cannot copy record condition operand of type %s".formatted(type.getTypeName()), exception);
        }
    }

    public enum Operator {

        EQUAL, NOT_EQUAL, GREATER, GREATER_OR_EQUAL, LESS, LESS_OR_EQUAL, BETWEEN, IN, NOT_IN, IS_NULL, IS_NOT_NULL,
        CONTAINS, STARTS_WITH, ENDS_WITH, CONTAINS_ELEMENT, CONTAINS_ALL, CONTAINS_ANY, CONTAINS_KEY, CONTAINS_VALUE, CONTAINS_ENTRY, IS_EMPTY, IS_NOT_EMPTY;

        public final boolean isRange() {
            return switch (this) {
                case GREATER, GREATER_OR_EQUAL, LESS, LESS_OR_EQUAL, BETWEEN -> true;
                default -> false;
            };
        }
    }
}