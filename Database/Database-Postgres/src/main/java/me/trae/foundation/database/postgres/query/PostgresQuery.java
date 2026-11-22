package me.trae.foundation.database.postgres.query;

import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.query.condition.Condition;
import me.trae.foundation.database.api.query.order.Direction;
import me.trae.foundation.database.api.query.order.Order;
import me.trae.foundation.database.postgres.field.PostgresFields;
import me.trae.foundation.database.postgres.write.WriteColumns;
import org.jooq.Field;
import org.jooq.OrderField;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

public final class PostgresQuery {

    public static List<org.jooq.Condition> conditions(final Query query, final String tenant, final WriteColumns columns) {
        final List<org.jooq.Condition> conditions = query.getConditions().stream()
                .map(condition -> condition(condition, columns))
                .collect(Collectors.toCollection(ArrayList::new));

        if (tenant != null) {
            conditions.add(PostgresFields.TENANT.eq(tenant));
        }

        return conditions;
    }

    public static List<OrderField<?>> orders(final Query query) {
        return query.getOrders().stream()
                .map(PostgresQuery::order)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private static org.jooq.Condition condition(final Condition condition, final WriteColumns columns) {
        final Field<Object> field = DSL.field(DSL.name(condition.getColumn()));

        final Object value = columns.stored(condition.getColumn(), condition.getValue());

        return switch (condition.getOperator()) {
            case EQUALS -> field.eq(value);
            case NOT_EQUALS -> field.ne(value);
            case GREATER_THAN -> field.gt(value);
            case LESS_THAN -> field.lt(value);
            case IN -> field.in(Collection.class.cast(value));
            case CONTAINS -> field.contains(value);
        };
    }

    private static OrderField<?> order(final Order order) {
        final Field<Object> field = DSL.field(DSL.name(order.getColumn()));

        return order.getDirection() == Direction.ASCENDING ? field.asc() : field.desc();
    }
}