package org.dreamcat.elasticsearch.sql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A sequential write block submitted with BEGIN ... END. */
public final class SqlBatch implements SqlCommand {

    public final List<SqlCommand> commands;

    SqlBatch(List<SqlCommand> commands) {
        this.commands = Collections.unmodifiableList(new ArrayList<>(commands));
    }
}
