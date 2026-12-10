package org.teraschool.server;

import java.util.List;
import java.util.Set;
import org.teraschool.identity.api.ListViewPreferences;

record ExportColumnSettings(
    String exportType,
    List<ExportColumnCatalog.Column> columns,
    Set<String> availableColumns,
    ListViewPreferences.View preferences,
    String defaultFrom,
    String defaultTo) {
  ExportColumnSettings {
    columns = List.copyOf(columns);
    availableColumns = Set.copyOf(availableColumns);
  }
}
