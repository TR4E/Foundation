package me.trae.foundation.database.api.exception;

import lombok.Getter;

import java.util.UUID;

@Getter
public final class UncertainCommitException extends UncertainWriteException {

    private final UUID receiptId;

    public UncertainCommitException(final UUID receiptId, final Throwable cause) {
        super("Could not confirm PostgreSQL commit receipt %s".formatted(receiptId), cause);
        this.receiptId = receiptId;
    }
}