package org.dreamcat.elasticsearch.jdbc;

import java.sql.SQLException;
import java.util.List;

public interface EsPageInfo {

    List<Object> getLastSortValues() throws SQLException;
}
