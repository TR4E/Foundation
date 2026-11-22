package me.trae.foundation.database.index.stripe;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class IndexStripes {

    private static final int STRIPES = 64;

    private final List<Object> stripeList = Stream.generate(Object::new).limit(STRIPES).collect(Collectors.toCollection(ArrayList::new));

    public Object of(final UUID id) {
        return this.stripeList.get(Math.floorMod(id.hashCode(), STRIPES));
    }
}