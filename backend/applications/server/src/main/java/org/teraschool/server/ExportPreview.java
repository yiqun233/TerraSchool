package org.teraschool.server;

record ExportPreview(long rowCount, int columnCount, int maxRows, boolean overLimit) {}
