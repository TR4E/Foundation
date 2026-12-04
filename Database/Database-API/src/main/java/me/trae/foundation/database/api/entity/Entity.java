package me.trae.foundation.database.api.entity;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.UUID;

@AllArgsConstructor
@Getter
public abstract class Entity {

    private final UUID id;
}