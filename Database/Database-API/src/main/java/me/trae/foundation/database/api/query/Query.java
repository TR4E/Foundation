package me.trae.foundation.database.api.query;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.function.Function;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
public final class Query<E extends Entity> {

    private final Class<E> entityType;
    private final List<Filter<E>> filters;
    private final List<Order<E>> orders;
    private final int limit;

    @Getter(AccessLevel.NONE)
    private final int pathCount;

    public static <E extends Entity> Query<E> create(final Class<E> entityType) {
        if (entityType == null) {
            throw new IllegalArgumentException("An entity type is required");
        }

        return new Query<>(entityType, Collections.emptyList(), Collections.emptyList(), 0, 0);
    }

    public <Value> Query<E> where(final Property<E, Value> property, final Condition<Value> condition) {
        return this.add(property, condition, false);
    }

    public Query<E> where(final Query<E> group) {
        return this.addGroup(group, false);
    }

    public <Value> Query<E> orWhere(final Property<E, Value> property, final Condition<Value> condition) {
        return this.add(property, condition, true);
    }

    public Query<E> orWhere(final Query<E> group) {
        return this.addGroup(group, true);
    }

    public Query<E> sort(final Property<E, ?> property, final Sort sort) {
        if (property == null || sort == null) {
            throw new IllegalArgumentException("A sort property and direction are required");
        }

        this.validateType(property.getEntityType());
        Condition.validateSort(property);

        return new Query<>(this.entityType, this.filters, append(this.orders, new Order<>(property, sort)), this.limit, this.pathCount);
    }

    public Query<E> limit(final int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("Limit must be greater than zero");
        }

        return new Query<>(this.entityType, this.filters, this.orders, limit, this.pathCount);
    }

    public boolean matches(final E entity) {
        return this.matches(entity, this.pathCount < 2 ? null : new IdentityHashMap<>());
    }

    public <Result> Result combine(final Function<Filter<E>, Result> condition, final BinaryOperator<Result> and, final BinaryOperator<Result> or, final Result empty) {
        Result disjunction = null;
        Result conjunction = null;

        for (final Filter<E> filter : this.filters) {
            final Result term = filter.group() == null ? condition.apply(filter) : filter.group().combine(condition, and, or, empty);

            if (conjunction == null || filter.alternative()) {
                if (conjunction != null) {
                    disjunction = disjunction == null ? conjunction : or.apply(disjunction, conjunction);
                }

                conjunction = term;
            } else {
                conjunction = and.apply(conjunction, term);
            }
        }

        if (conjunction == null) {
            return empty;
        }

        return disjunction == null ? conjunction : or.apply(disjunction, conjunction);
    }

    public Comparator<E> comparator() {
        return (first, second) -> {
            for (final Order<E> order : this.orders) {
                final Object left = order.property().get(first);
                final Object right = order.property().get(second);

                if (left == null || right == null) {
                    if (left != right) {
                        return left == null ? 1 : -1;
                    }

                    continue;
                }

                final int comparison = order.sort() == Sort.ASCENDING ? Condition.compare(left, right) : Condition.compare(right, left);

                if (comparison != 0) {
                    return comparison;
                }
            }

            return Condition.compare(first.getId(), second.getId());
        };
    }

    private boolean matches(final E entity, final IdentityHashMap<Property<E, ?>, JsonNode> jsonByProperty) {
        boolean matches = true;

        for (final Filter<E> filter : this.filters) {
            if (filter.alternative()) {
                if (matches) {
                    return true;
                }

                matches = true;
            }

            if (!matches) {
                continue;
            }

            if (filter.group() != null) {
                matches = filter.group().matches(entity, jsonByProperty);
            } else if (jsonByProperty != null && filter.condition().getFieldType() != null) {
                final JsonNode json = jsonByProperty.computeIfAbsent(filter.property(), property -> filter.condition().json(property, entity));

                matches = filter.condition().matchesPath(json);
            } else {
                matches = filter.condition().matches(filter.property(), entity);
            }
        }

        return matches;
    }

    private <Value> Query<E> add(final Property<E, Value> property, final Condition<Value> condition, final boolean alternative) {
        if (property == null || condition == null) {
            throw new IllegalArgumentException("A query property and condition are required");
        }

        this.validateType(property.getEntityType());
        condition.validate(property);

        final int count = condition.getFieldType() == null ? this.pathCount : Math.min(2, this.pathCount + 1);

        return new Query<>(this.entityType, append(this.filters, new Filter<>(property, condition, null, alternative && !this.filters.isEmpty())), this.orders, this.limit, count);
    }

    private Query<E> addGroup(final Query<E> group, final boolean alternative) {
        if (group == null || group.filters.isEmpty() || !group.orders.isEmpty() || group.limit != 0) {
            throw new IllegalArgumentException("A query group requires filters and accepts no sorting or limit");
        }

        this.validateType(group.entityType);

        return new Query<>(this.entityType, append(this.filters, new Filter<>(null, null, group, alternative && !this.filters.isEmpty())), this.orders, this.limit, Math.min(2, this.pathCount + group.pathCount));
    }

    private void validateType(final Class<E> type) {
        if (this.entityType != type) {
            throw new IllegalArgumentException("Query properties must belong to the same entity type");
        }
    }

    private static <Value> List<Value> append(final List<Value> values, final Value value) {
        final List<Value> copy = new ArrayList<>(values);

        copy.add(value);

        return List.copyOf(copy);
    }

    public record Filter<E extends Entity>(Property<E, ?> property, Condition<?> condition, Query<E> group, boolean alternative) {
    }

    public record Order<E extends Entity>(Property<E, ?> property, Sort sort) {
    }
}