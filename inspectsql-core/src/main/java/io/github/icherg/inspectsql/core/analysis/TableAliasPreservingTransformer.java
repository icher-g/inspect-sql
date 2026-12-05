package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Node;
import io.sqm.core.QueryTable;
import io.sqm.core.ValuesTable;
import io.sqm.core.transform.RecursiveNodeTransformer;

// The SQM 0.5.1 visitors lose aliases when rebuilding these tables (SQM #524).
abstract class TableAliasPreservingTransformer extends RecursiveNodeTransformer {
    @Override
    public Node visitQueryTable(QueryTable table) {
        var query = apply(table.query());
        return query == table.query() ? table : QueryTable.of(query, table.alias(), table.columnAliases());
    }

    @Override
    public Node visitValuesTable(ValuesTable table) {
        var values = apply(table.values());
        return values == table.values() ? table : ValuesTable.of(values, table.alias(), table.columnAliases());
    }
}
