package me.trae.foundation.database.api.query;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.function.Function;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
public final class Query<E extends Entity> {

    private final Class<E> entityType;
    private final List<Filter<E>> filters;
    private final List<Order<E>> orders;
    private final Limit limit;

    public static <E extends Entity> Query<E> create() {
        return new Query<>(null, Collections.emptyList(), Collections.emptyList(), null);
    }

    public <Value> Query<E> where(final Property<E, Value> property, final Condition condition) {
        return this.add(property, condition, false);
    }

    public Query<E> where(final Query<E> group) {
        return this.addGroup(group, false);
    }

    public <Value> Query<E> orWhere(final Property<E, Value> property, final Condition condition) {
        return this.add(property, condition, true);
    }

    public Query<E> orWhere(final Query<E> group) {
        return this.addGroup(group, true);
    }

    public Query<E> sort(final Property<E, ?> property, final Sort sort) {
        if (property == null || sort == null) {
            throw new IllegalArgumentException("A sort property and direction are required");
        }

        Condition.validateSort(property);

        return new Query<>(this.checkType(property.getEntityType()), this.filters, append(this.orders, new Order<>(property, sort)), this.limit);
    }

    public Query<E> limit(final int limit) {
        return new Query<>(this.entityType, this.filters, this.orders, new Limit(limit));
    }

    public boolean matches(final E entity) {
        boolean matches = true;

        for (final Filter<E> filter : this.filters) {
            if (filter.alternative()) {
                if (matches) {
                    return true;
                }

                matches = true;
            }

            if (matches) {
                matches = filter.group() == null ? filter.condition().matches(filter.property(), entity) : filter.group().matches(entity);
            }
        }

        return matches;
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

    private <Value> Query<E> add(final Property<E, Value> property, final Condition condition, final boolean alternative) {
        if (property == null || condition == null) {
            throw new IllegalArgumentException("A query property and condition are required");
        }

        condition.validate(property);

        return new Query<>(this.checkType(property.getEntityType()), append(this.filters, new Filter<>(property, condition, null, alternative && !this.filters.isEmpty())), this.orders, this.limit);
    }

    private Query<E> addGroup(final Query<E> group, final boolean alternative) {
        if (group == null || group.filters.isEmpty() || !group.orders.isEmpty() || group.limit != null) {
            throw new IllegalArgumentException("A query group requires filters and accepts no sorting or limit");
        }

        return new Query<>(this.checkType(group.entityType), append(this.filters, new Filter<>(null, null, group, alternative && !this.filters.isEmpty())), this.orders, this.limit);
    }

    private Class<E> checkType(final Class<E> type) {
        if (this.entityType != null && this.entityType != type) {
            throw new IllegalArgumentException("Query properties must belong to the same entity type");
        }

        return type;
    }

    private static <Value> List<Value> append(final List<Value> values, final Value value) {
        final List<Value> copy = new ArrayList<>(values);

        copy.add(value);

        return List.copyOf(copy);
    }

    public record Filter<E extends Entity>(Property<E, ?> property, Condition condition, Query<E> group, boolean alternative) {
    }

    public record Order<E extends Entity>(Property<E, ?> property, Sort sort) {
    }
}