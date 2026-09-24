package org.dreamcat.elasticsearch.sql;

public final class SqlDescribe implements SqlCommand {

    public final String index;

    SqlDescribe(String index) {
        this.index = index;
    }
}
