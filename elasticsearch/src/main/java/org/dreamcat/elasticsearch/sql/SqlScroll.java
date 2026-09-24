package org.dreamcat.elasticsearch.sql;

public final class SqlScroll implements SqlCommand {

    public final String name;
    public final String keepAlive;
    public final boolean close;

    SqlScroll(String name, String keepAlive, boolean close) {
        this.name = name;
        this.keepAlive = keepAlive;
        this.close = close;
    }

    public static final class Open {

        public final String name;
        public final String keepAlive;
        public final int batchSize;

        Open(String name, String keepAlive, int batchSize) {
            this.name = name;
            this.keepAlive = keepAlive;
            this.batchSize = batchSize;
        }
    }
}
