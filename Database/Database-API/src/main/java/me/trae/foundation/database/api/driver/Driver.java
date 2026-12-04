package me.trae.foundation.database.api.driver;

public interface Driver extends AutoCloseable {

    void open() throws Exception;
}