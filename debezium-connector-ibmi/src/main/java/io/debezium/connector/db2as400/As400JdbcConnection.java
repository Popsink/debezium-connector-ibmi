/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.connector.db2as400;

import static io.debezium.config.CommonConnectorConfig.DRIVER_CONFIG_PREFIX;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400JDBCDriverForcedCcsid;
import com.ibm.as400.access.AS400JDBCDriverRegistration;

import io.debezium.config.Configuration;
import io.debezium.connector.db2as400.As400ConnectorConfig.TableNamingConvention;
import io.debezium.connector.db2as400.conversion.UntaggedText;
import io.debezium.ibmi.db2.journal.retrieve.Connect;
import io.debezium.ibmi.db2.journal.retrieve.DdsKeys;
import io.debezium.ibmi.db2.journal.retrieve.DdsKeys.DdsKey;
import io.debezium.ibmi.db2.journal.retrieve.FileFilter;
import io.debezium.ibmi.db2.journal.retrieve.JdbcFileDecoder;
import io.debezium.ibmi.db2.journal.retrieve.UntaggedColumns;
import io.debezium.jdbc.JdbcConfiguration;
import io.debezium.jdbc.JdbcConnection;
import io.debezium.relational.Column;
import io.debezium.relational.ColumnEditor;
import io.debezium.relational.TableId;
import io.debezium.relational.Tables.ColumnNameFilter;
import io.debezium.relational.Tables.TableFilter;

public class As400JdbcConnection extends JdbcConnection implements Connect<Connection, SQLException> {
    private static final Logger log = LoggerFactory.getLogger(As400JdbcConnection.class);
    private static final String URL_PATTERN = "jdbc:as400://${" + JdbcConfiguration.HOSTNAME + "}/${"
            + JdbcConfiguration.DATABASE + "}";
    private final JdbcConfiguration config;
    private final int fromCcsid;
    private final int toCcsid;
    /** See {@link As400ConnectorConfig#DDS_KEY_REQUIRE_UNIQUE}. */
    private final boolean requireUniqueDdsKey;
    private final TableNamingConvention tableNamingConvention;
    private final DdsKeys.Reader ddsKeyReader = new DdsKeys.Reader();
    private boolean registered = false;
    /** Set by the schema, which owns the decoder; null until then, when no column is read as text. */
    private UntaggedColumns untaggedColumns;

    /** Skip the {@link Connection#isValid} liveness round-trip if we validated within this window. */
    private static final long VALIDATION_INTERVAL_MS = 2_000;
    private long lastValidatedEpochMs = 0;
    /** See {@link As400ConnectorConfig#CONNECTION_PROBE_TIMEOUT_MS}. */
    private final int validationTimeoutMs;
    /** Confirms a failed {@link Connection#isValid} before the connection is replaced. */
    static final String CONFIRM_DEAD_SQL = "values 1";

    /** What one liveness probe concluded; only {@link #DEAD} replaces the connection. */
    enum Probe {
        ALIVE,
        /** {@code isValid} failed, yet a statement then succeeded: slow, not dead. */
        SLOW,
        DEAD
    }

    private static final String GET_DATABASE_NAME = "values ( CURRENT_SERVER )";
    private static final String GET_SYSTEM_TABLE_NAME = "select trim(system_table_name) from qsys2.systables where system_table_schema=? AND table_name=?";
    /**
     * Matches on either name, as loosely as {@link #GET_TABLE_TYPE}: the captured set may name a table by
     * its long or its system name, and {@code SYSTEM_TABLE_NAME} comes back delimited when it is not an
     * ordinary identifier. The placeholder list is bound twice, once per column. The type comes along so the
     * same round trip also answers {@link #getTableType}.
     */
    private static final String GET_SYSTEM_TABLE_NAMES = """
            select trim(system_table_name), trim(table_name), trim(table_type) from qsys2.systables
            where system_table_schema=?
            and (upper(table_name) in (%1$s) or upper(replace(system_table_name, '"', '')) in (%1$s))
            """;
    /** Table names per {@code IN} list, two bind parameters each, so a whole-library include list stays inside any statement limit. */
    private static final int SYSTEM_NAME_BATCH_SIZE = 500;

    private static final String GET_TABLE_NAME = "select trim(table_name) from qsys2.systables where system_table_schema=? AND system_table_name=?";
    /**
     * Deliberately the loosest of the catalog lookups here, because a miss drops the table: the include list
     * may name a table by its long or its system name, in any case (the journal RPC calls upper-case it
     * anyway), and {@code SYSTEM_TABLE_NAME} comes back delimited - {@code "Vue10002"} - when it is not an
     * ordinary identifier.
     */
    private static final String GET_TABLE_TYPE = """
            select trim(table_type) from qsys2.systables
            where upper(system_table_schema)=upper(?)
            AND (upper(table_name)=upper(?) OR upper(replace(system_table_name, '"', ''))=upper(?))
            """;
    /** One row per member; both names returned, matching as loose as {@link #GET_TABLE_TYPE} because a miss can drop the table. */
    private static final String TABLES_WITH_MEMBERS = """
            select distinct upper(table_name), upper(replace(system_table_name, '"', ''))
            from qsys2.syspartitionstat where upper(system_table_schema)=upper(?)
            """;
    /**
     * Run on every clear, so the schema is matched exactly (the journal gives its system name): wrapped in
     * {@code upper()} like {@link #TABLES_WITH_MEMBERS}, it took 0.6 s a call on PUB400, 0.17 s like this.
     */
    private static final String MEMBER_COUNT = """
            select count(*) from qsys2.syspartitionstat
            where system_table_schema=? and upper(replace(system_table_name, '"', ''))=upper(?)
            """;
    /**
     * {@code SYSCOLUMNS}, not {@code SYSCOLUMNS2.INTERNAL_FIELD_NAME}, which only exists from 7.3 TR11 / 7.4 TR5
     * and equals {@code SYSTEM_COLUMN_NAME} on every physical file (data-plane#7091). The list is bound twice:
     * the index names may be long or system names. Ordinal order is the order the key had before #7091, and
     * the key schema keeps it; {@code SYSCOLUMNS} alone returns the rows alphabetically.
     */
    static final String GET_INDEX_COLUMN_NAMES = """
            SELECT COLUMN_NAME, SYSTEM_COLUMN_NAME
            FROM qsys2.SYSCOLUMNS WHERE SYSTEM_TABLE_SCHEMA=? AND TABLE_NAME=?
            AND (COLUMN_NAME IN (%1$s) OR SYSTEM_COLUMN_NAME IN (%1$s))
            ORDER BY ORDINAL_POSITION
            """;

    private final Map<String, String> systemToLongTableName = new HashMap<>();
    private final Map<String, Optional<String>> longToSystemTableName = new HashMap<>();
    /** {@code TABLE_TYPE} by upper-cased {@code schema.name}, under both names, as {@link #GET_TABLE_TYPE} matches. */
    private final Map<String, String> tableTypeByUpperName = new HashMap<>();
    private final String realDatabaseName;

    /**
     * threads should be used in communication with the host servers - timeouts might not work as expected when true - default false
     *
     * date format the default is 2 digit date 1940->2039 set this to 'iso' or make sure you only have dates in this range, performance is abysmal if you don't not to mention lots of missing data
     *
     * prompt = do you want a GUI prompt for the password if the password is wrong
     */
    private static Map<String, String> jdbcDefaults = Map.of("thread used", "false",
            "keep alive", "true",
            "date format", "iso",
            "errors", "full",
            "prompt", "false");

    private static final ConnectionFactory FACTORY = JdbcConnection.patternBasedFactory(URL_PATTERN,
            AS400JDBCDriverForcedCcsid.class.getName(), As400JdbcConnection.class.getClassLoader());

    public As400JdbcConnection(JdbcConfiguration config) {
        super(withDefaults(config), FACTORY, "\"", "\"");
        this.fromCcsid = config.getInteger(As400ConnectorConfig.FROM_CCSID);
        this.toCcsid = config.getInteger(As400ConnectorConfig.TO_CCSID);
        this.requireUniqueDdsKey = config.getBoolean(As400ConnectorConfig.DDS_KEY_REQUIRE_UNIQUE);
        this.tableNamingConvention = TableNamingConvention.of(config.getString(As400ConnectorConfig.TABLE_NAMING_CONVENTION));
        this.validationTimeoutMs = config.getInteger(As400ConnectorConfig.CONNECTION_PROBE_TIMEOUT_MS);
        this.config = config;
        realDatabaseName = retrieveRealDatabaseName();
        log.debug("connection: {}", connectionString());
    }

    static JdbcConfiguration withDefaults(JdbcConfiguration config) {
        JdbcConfiguration.Builder defaults = JdbcConfiguration.create();

        for (Map.Entry<String, String> e : jdbcDefaults.entrySet()) {
            if (!config.hasKey(e.getKey())) {
                defaults.with(e.getKey(), e.getValue());
            }
        }

        Configuration driverConfigWithDefaults = config.merge(defaults.build()).merge(config.subset(DRIVER_CONFIG_PREFIX, true));
        return JdbcConfiguration.adapt(driverConfigWithDefaults);
    }

    public String connectionString() {
        return this.connectionString(URL_PATTERN);
    }

    /**
     * Translate {@code table.include.list} into the journal's raw schema.table filters.
     *
     * <p>An entry that does not exist is dropped whatever {@code errors.tolerance} says, because Debezium
     * ignores include-list entries with no matching table everywhere else; the journal path must not be the
     * one component that refuses to start over it.</p>
     *
     * @param skipUncapturable when true ({@code errors.tolerance=all}) an SQL view is dropped too; when
     *        false it is passed through and fails later, when its journal is resolved
     */
    public List<FileFilter> shortIncludes(String schema, String includes, boolean skipUncapturable) {
        if (includes == null || includes.isBlank()) {
            return Collections.<FileFilter> emptyList();
        }
        final List<IncludeEntry> entries = new ArrayList<>();
        for (String tableName : includes.split(",")) {
            String schemaName = "";
            int o = tableName.lastIndexOf('.');
            if (o > 0) {
                schemaName = tableName.substring(0, o);
                tableName = tableName.substring(o + 1);
            }

            // This handles the case where the table name has been specified as "database.schema.table"
            if (!"".equals(schemaName)) {
                o = schemaName.lastIndexOf('.');
                if (o > 0) {
                    schemaName = schemaName.substring(o + 1);
                }
            }

            if ("".equals(schemaName)) {
                schemaName = schema;
            }

            // AS400 does not handle double-quote escaping, so remove them before building FileFilter object
            entries.add(new IncludeEntry(schemaName, tableName.replaceAll("\"", "")));
        }

        // One round trip per schema; the per-table lookups below used to cost two each, serially, which put a
        // hard ceiling on the include list at the task-start budget (issue #71). They remain the fallback.
        final Map<String, List<String>> tablesBySchema = new LinkedHashMap<>();
        for (final IncludeEntry entry : entries) {
            tablesBySchema.computeIfAbsent(entry.schema(), k -> new ArrayList<>()).add(entry.table());
        }
        for (final Map.Entry<String, List<String>> perSchema : tablesBySchema.entrySet()) {
            try {
                getAllSystemNames(perSchema.getKey(), perSchema.getValue());
            }
            catch (final SQLException e) {
                log.warn("failed to prefetch the catalog entries of schema {}, resolving its tables one by one", perSchema.getKey(), e);
            }
            catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("interrupted while prefetching the catalog entries of schema {}", perSchema.getKey(), e);
            }
        }

        final List<FileFilter> r = new ArrayList<>();
        for (final IncludeEntry entry : entries) {
            final String tableSchema = entry.schema();
            final String bareTableName = entry.table();
            final IncludedObject included = classify(tableSchema, bareTableName);
            if (included == IncludedObject.MISSING) {
                log.error("dropping {}.{} from the journal filters, no such table - nothing will be captured for it",
                        tableSchema, bareTableName);
                continue;
            }
            if (included == IncludedObject.VIEW && skipUncapturable) {
                log.error("errors.tolerance=all: dropping SQL view {}.{} from the journal filters, a view has no "
                        + "journal of its own - nothing will be captured for it", tableSchema, bareTableName);
                continue;
            }
            getSystemName(tableSchema, bareTableName).map(x -> r.add(new FileFilter(tableSchema, x)));
        }
        return r;
    }

    private record IncludeEntry(String schema, String table) {
    }

    /** What the SQL catalog says about an entry of {@code table.include.list}. */
    private enum IncludedObject {
        CAPTURABLE,
        VIEW,
        MISSING
    }

    /**
     * Classify an included table from the SQL catalog. A failure of the lookup itself counts as
     * {@link IncludedObject#CAPTURABLE}, so a catalog hiccup cannot drop a table that is perfectly fine.
     */
    private IncludedObject classify(String schemaName, String tableName) {
        final String tableType;
        try {
            tableType = getTableType(schemaName, tableName);
        }
        catch (final SQLException e) {
            log.error("failed to look up the type of {}.{}, keeping it in the journal filters", schemaName, tableName, e);
            return IncludedObject.CAPTURABLE;
        }
        if (tableType == null) {
            return IncludedObject.MISSING;
        }
        return "V".equals(tableType) ? IncludedObject.VIEW : IncludedObject.CAPTURABLE;
    }

    /** The {@code TABLE_TYPE} of a table named by its long or system name, null when there is no such object. */
    String getTableType(String schemaName, String tableName) throws SQLException {
        final String cached = tableTypeByUpperName.get(typeKey(schemaName, tableName));
        if (cached != null) {
            return cached;
        }
        return prepareQueryAndMap(GET_TABLE_TYPE,
                call -> {
                    call.setString(1, schemaName);
                    call.setString(2, tableName);
                    call.setString(3, tableName);
                },
                singleResultMapper(rs -> rs.getString(1).trim(), (String) null,
                        String.format("no entry in qsys2.systables for %s.%s", schemaName, tableName)));
    }

    private static String typeKey(String schemaName, String tableName) {
        return String.format("%s.%s", schemaName.toUpperCase(), tableName.toUpperCase());
    }

    /** Upper-cased long and system names of every file in the schema that still has a member; a file without one fails any SQL access with {@code SQL0204}. */
    public Set<String> tablesWithMembers(String schemaName) throws SQLException {
        return prepareQueryAndMap(TABLES_WITH_MEMBERS,
                call -> call.setString(1, schemaName),
                rs -> {
                    final Set<String> names = new HashSet<>();
                    while (rs.next()) {
                        names.add(rs.getString(1).trim());
                        names.add(rs.getString(2).trim());
                    }
                    return names;
                });
    }

    /** Read live, never cached: a member can be added while the connector runs. */
    public int memberCount(String schemaName, String systemTableName) throws SQLException {
        return prepareQueryAndMap(MEMBER_COUNT,
                call -> {
                    call.setString(1, schemaName);
                    call.setString(2, systemTableName);
                },
                rs -> rs.next() ? rs.getInt(1) : 0);
    }

    public String getRealDatabaseName() {
        return realDatabaseName;
    }

    private String retrieveRealDatabaseName() {
        try {
            return queryAndMap(GET_DATABASE_NAME,
                    singleResultMapper(rs -> rs.getString(1).trim(), "Could not retrieve database name"));
        }
        catch (final SQLException e) {
            throw new RuntimeException("Couldn't obtain database name", e);
        }
    }

    @Override
    protected List<String> readPrimaryKeyOrUniqueIndexNames(DatabaseMetaData metadata, TableId id) throws SQLException {
        final List<String> pkColumnNames = readPrimaryKeyNames(metadata, id);
        if (!pkColumnNames.isEmpty()) {
            return pkColumnNames;
        }

        final DdsKey ddsKey = readDdsKey(id);
        final List<String> ddsColumnNames = ddsKey.asRecordKey(isUniqueDdsKeyRequired(), id.schema(), id.table());
        if (!ddsColumnNames.isEmpty()) {
            return ddsColumnNames;
        }
        // Only a file with no keyed access path at all falls through to the unique indices. A file whose
        // access path was refused for allowing duplicates stays unkeyed instead, because the journal
        // decoder resolves the key of the same table without this fallback: keying the snapshot of a
        // table differently from the stream that continues it is worse than leaving it unkeyed.
        if (!ddsKey.columns().isEmpty()) {
            return ddsColumnNames;
        }

        final List<String> uniqueIndexNames = readTableUniqueIndices(metadata, id);
        return uniqueIndexNames.isEmpty() ? uniqueIndexNames : mapIndexColumnsToLongNames(id, uniqueIndexNames);
    }

    /** See {@link As400ConnectorConfig#DDS_KEY_REQUIRE_UNIQUE}. */
    protected boolean isUniqueDdsKeyRequired() {
        return requireUniqueDdsKey;
    }

    /**
     * The keyed access path of a file, with the uniqueness that decides whether it can be its primary
     * key - see {@link DdsKeys}. A file created in SQL has none and reads empty.
     */
    protected DdsKey readDdsKey(TableId id) throws SQLException {
        return ddsKeyReader.read(connection(), id.schema(), id.table());
    }

    /**
     * The long names, in ordinal order, of the columns a unique index names. jt400's {@code getIndexInfo} returns
     * long names; a driver set up otherwise returns system names, so either resolves.
     */
    protected List<String> mapIndexColumnsToLongNames(TableId id, List<String> indexColumnNames) throws SQLException {
        final String placeholders = indexColumnNames.stream()
                .map(s -> "?")
                .collect(Collectors.joining(", "));
        final List<String[]> rows = prepareQueryAndMap(String.format(GET_INDEX_COLUMN_NAMES, placeholders),
                call -> {
                    call.setString(1, id.schema());
                    call.setString(2, id.table());
                    final int n = indexColumnNames.size();
                    for (int i = 0; i < n; i++) {
                        call.setString(i + 3, indexColumnNames.get(i));
                        call.setString(i + 3 + n, indexColumnNames.get(i));
                    }
                },
                rs -> {
                    final List<String[]> longAndSystemNames = new ArrayList<>();
                    while (rs.next()) {
                        longAndSystemNames.add(new String[]{ rs.getString(1).trim(), rs.getString(2).trim() });
                    }
                    return longAndSystemNames;
                });
        return resolveIndexColumns(id, indexColumnNames, rows);
    }

    /**
     * Resolves each index name on a column's long name first, then on its system name: the name of one column
     * can be the system name of another, and the driver returns long names. {@code rows} are
     * {@code {long name, system name}} in ordinal order.
     *
     * @return empty when a name matches no column (a null one included: Debezium pads a position
     *         {@code getIndexInfo} skipped with one), or when two names land on one column, so the table is left
     *         without a key: a key missing one of the index's columns would merge distinct rows in any keyed
     *         destination.
     */
    static List<String> resolveIndexColumns(TableId id, List<String> indexColumnNames, List<String[]> rows) {
        final Set<String> resolved = new HashSet<>();
        for (String name : indexColumnNames) {
            final String wanted = name == null ? null : name.trim();
            final Optional<String> column = rows.stream().filter(r -> r[0].equals(wanted)).map(r -> r[0]).findFirst()
                    .or(() -> rows.stream().filter(r -> r[1].equals(wanted)).map(r -> r[0]).findFirst());
            if (column.isEmpty()) {
                log.warn("{}: the unique index column {} matches no column of the table, so it is read without a key; "
                        + "index columns {}, table columns {}", id, wanted, indexColumnNames,
                        rows.stream().map(r -> r[0] + "/" + r[1]).toList());
                return List.of();
            }
            if (!resolved.add(column.get())) {
                log.warn("{}: the unique index columns {} name the column {} twice, so it is read without a key; "
                        + "table columns {}", id, indexColumnNames, column.get(),
                        rows.stream().map(r -> r[0] + "/" + r[1]).toList());
                return List.of();
            }
        }
        return rows.stream().map(r -> r[0]).filter(resolved::contains).toList();
    }

    /**
     * Refuses a unique index whose key names no column, as a derived key can: Debezium drops such a row, so a
     * trailing one left a key short of it, unique no longer (data-plane#7091). The next unique index is taken.
     */
    @Override
    protected boolean isTableUniqueIndexIncluded(String indexName, String columnName) {
        if (columnName == null) {
            log.warn("The unique index {} has a key naming no column, so it is not used as a record key", indexName);
            return false;
        }
        return true;
    }

    @Override
    protected Map<TableId, List<Column>> getColumnsDetails(String databaseCatalog, String schemaNamePattern,
                                                           String tableName, TableFilter tableFilter, ColumnNameFilter columnFilter, DatabaseMetaData metadata,
                                                           final Set<TableId> viewIds)
            throws SQLException {
        final Map<TableId, List<Column>> columnsByTable = new HashMap<>();
        try (ResultSet columnMetadata = metadata.getColumns(databaseCatalog, schemaNamePattern, tableName, null)) {
            while (columnMetadata.next()) {
                final String catalogName = columnMetadata.getString(1);
                final String schemaName = columnMetadata.getString(2);
                final String metaTableName = columnMetadata.getString(3);
                final TableId tableId = new TableId(catalogName, schemaName, metaTableName);

                // exclude views and non-captured tables
                if (viewIds.contains(tableId) || (tableFilter != null && !tableFilter.isIncluded(tableId))) {
                    continue;
                }

                // add all included columns
                readTableColumn(columnMetadata, tableId, columnFilter).ifPresent(column -> {
                    columnsByTable.computeIfAbsent(tableId, t -> new ArrayList<>()).add(column.create());
                });
            }
        }
        return columnsByTable;
    }

    /**
     * Warms the long-name/system-name caches for the given tables of a schema, in one round trip per batch
     * rather than the one-per-table lookups {@link #getSystemName} and {@link #getLongName} would otherwise
     * each make on a cache miss.
     * <p>
     * Scoped to the tables asked for, not to the whole schema. Only captured tables are ever looked up
     * afterwards, so fetching a mapping for every table in the library made schema discovery scale with the
     * size of the source rather than with {@code table.include.list} - hundreds of rows and tens of seconds
     * on every connector start on a long-lived IBM i system, undoing the scoping the column read before it
     * already applies. A table missing from the result is not an error: it resolves lazily on first use.
     * Tables an earlier call already resolved are not asked about again.
     */
    public void getAllSystemNames(String schemaName, Collection<String> tableNames) throws SQLException, InterruptedException {
        final List<String> names = tableNames.stream().map(String::toUpperCase).distinct()
                .filter(name -> !tableTypeByUpperName.containsKey(typeKey(schemaName, name)))
                .toList();
        if (names.isEmpty()) {
            return;
        }
        int fetched = 0;
        for (int from = 0; from < names.size(); from += SYSTEM_NAME_BATCH_SIZE) {
            fetched += fetchSystemNames(schemaName, names.subList(from, Math.min(from + SYSTEM_NAME_BATCH_SIZE, names.size())));
        }
        log.info("fetched {} name mappings for the {} captured tables of schema {}", fetched, names.size(), schemaName);
    }

    private int fetchSystemNames(String schemaName, List<String> tableNames) throws SQLException, InterruptedException {
        final String placeholders = tableNames.stream().map(n -> "?").collect(Collectors.joining(", "));
        // the blocking consumer returns nothing, so the row count comes back in a holder
        final int[] fetched = { 0 };
        prepareQueryWithBlockingConsumer(String.format(GET_SYSTEM_TABLE_NAMES, placeholders),
                call -> {
                    call.setString(1, schemaName);
                    for (int i = 0; i < tableNames.size(); i++) {
                        call.setString(i + 2, tableNames.get(i));
                        call.setString(i + 2 + tableNames.size(), tableNames.get(i));
                    }
                },
                rs -> {
                    while (rs.next()) {
                        final String systemName = rs.getString(1);
                        final String tableName = rs.getString(2);
                        final String tableType = rs.getString(3);
                        final String longKey = String.format("%s.%s", schemaName, tableName);
                        longToSystemTableName.put(longKey, Optional.of(systemName));
                        final String shortKey = String.format("%s.%s", schemaName, systemName);
                        systemToLongTableName.put(shortKey, tableName);
                        // the journal names a delimited system name bare, and so does a system-named TableId
                        systemToLongTableName.put(String.format("%s.%s", schemaName, systemName.replace("\"", "")), tableName);
                        if (tableType != null) {
                            tableTypeByUpperName.put(typeKey(schemaName, tableName), tableType);
                            tableTypeByUpperName.put(typeKey(schemaName, systemName.replace("\"", "")), tableType);
                        }
                        fetched[0]++;
                    }
                });
        return fetched[0];
    }

    public boolean isSystemNaming() {
        return tableNamingConvention == TableNamingConvention.SYSTEM;
    }

    /**
     * The id a table the catalog names by its long name is captured under. Under {@code system} its system name,
     * read from the cache only: the start-up prefetch of the include list ({@link #shortIncludes}) resolved every
     * captured table, so a miss is a table nobody captures and must not cost a catalog round trip (#71). It keeps
     * its long id, which no system-named include entry matches.
     */
    public TableId capturedId(TableId catalogId) {
        if (!isSystemNaming()) {
            return catalogId;
        }
        final Optional<String> systemName = longToSystemTableName.getOrDefault(
                String.format("%s.%s", catalogId.schema(), catalogId.table()), Optional.empty());
        return systemName.map(name -> new TableId(catalogId.catalog(), catalogId.schema(), name.replace("\"", "")))
                .orElse(catalogId);
    }

    /** The id the catalog (jt400's metadata, {@code QSYS2} by {@code TABLE_NAME}) knows a captured table by. */
    public TableId catalogId(TableId capturedId) {
        if (!isSystemNaming()) {
            return capturedId;
        }
        return new TableId(capturedId.catalog(), capturedId.schema(), getLongName(capturedId.schema(), capturedId.table()));
    }

    public Optional<String> getSystemName(String schemaName, String longTableName) {
        final String longKey = String.format("%s.%s", schemaName, longTableName);
        if (longToSystemTableName.containsKey(longKey)) {
            return longToSystemTableName.get(longKey);
        }
        else if (systemToLongTableName.containsKey(longKey)) {
            // a system name already resolved, as a system-named include entry is (#4600): no table carries it as its long name
            return Optional.of(longTableName);
        }
        else {
            try {
                String systemName = prepareQueryAndMap(GET_SYSTEM_TABLE_NAME,
                        call -> {
                            call.setString(1, schemaName);
                            call.setString(2, longTableName);
                        },
                        singleResultMapper(rs -> rs.getString(1).trim(), "Could not retrieve system table name"));
                if (systemName == null) {
                    systemName = longTableName;
                }
                final String systemKey = String.format("%s.%s", schemaName, systemName);
                final Optional<String> systemNameOpt = Optional.of(systemName);
                longToSystemTableName.put(longKey, systemNameOpt);
                systemToLongTableName.put(systemKey, longTableName);
                return systemNameOpt;
            }
            catch (IllegalStateException | SQLException e) {
                log.error("failed lookup for system name {}.{}", schemaName, longTableName, e);
                if (longTableName.length() > 10) {
                    return Optional.empty();
                }
                final String systemName = longTableName;
                final String systemKey = String.format("%s.%s", schemaName, systemName);
                longToSystemTableName.put(longKey, Optional.of(systemName));
                // a guess never overwrites what the catalog said: the long name a system-named id reads the catalog by
                systemToLongTableName.putIfAbsent(systemKey, longTableName);
                return Optional.of(systemName);
            }
        }
    }

    public String getLongName(String schemaName, String systemName) {
        final String systemKey = String.format("%s.%s", schemaName, systemName);
        if (schemaName.isEmpty() || systemName.isEmpty()) {
            return "";
        }
        if (systemToLongTableName.containsKey(systemKey)) {
            return systemToLongTableName.get(systemKey);
        }
        else {
            log.info("missed cache for {} {}", schemaName, systemName);
            String longTableName;
            try {
                longTableName = prepareQueryAndMap(GET_TABLE_NAME,
                        call -> {
                            call.setString(1, schemaName);
                            call.setString(2, systemName);
                        },
                        singleResultMapper(rs -> rs.getString(1).trim(), String.format("Could not retrieve long table name %s in %s", systemName, schemaName)));
                if (longTableName == null) {
                    log.warn("Failed to lookup table name {} in schema {}", systemName, schemaName);
                    longTableName = systemName;
                }
                final String longKey = String.format("%s.%s", schemaName, longTableName);
                longToSystemTableName.put(longKey, Optional.of(systemName));
                systemToLongTableName.put(systemKey, longTableName);
                return longTableName;
            }
            catch (IllegalStateException | SQLException e) {
                log.warn("failed lookup for long name {}.{}", schemaName, systemName, e);
                final String longKey = String.format("%s.%s", schemaName, systemName);
                longToSystemTableName.put(longKey, Optional.of(systemName));
                systemToLongTableName.put(systemKey, systemName);
                return systemName;
            }
        }
    }

    @Override
    public synchronized Connection connection() throws SQLException {
        if (fromCcsid > 0 && toCcsid > 0 && !registered) {
            AS400JDBCDriverRegistration.registerCcsidDriver();
            registered = true;
        }

        Connection conn = super.connection(true);
        // The host silently drops idle connections and isClosed() (checked by super) won't catch a half-dead
        // socket, so we probe with isValid() - a network round-trip.
        final long now = System.currentTimeMillis();
        if (now - lastValidatedEpochMs < VALIDATION_INTERVAL_MS) {
            return conn;
        }
        final long started = System.nanoTime();
        final Probe probe = probe(conn, validationTimeoutMs);
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        switch (probe) {
            case DEAD -> {
                log.info("connection dead closing: the probe failed after {} ms (timeout {} ms) and a statement failed too",
                        elapsedMs, validationTimeoutMs);
                try {
                    super.close();
                }
                catch (final Exception e) {
                    // we can ignore this we just need a new connection
                }
                conn = super.connection(true);
            }
            case SLOW -> log.warn("connection probe failed after {} ms (timeout {} ms) but a statement succeeded: slow link, keeping the connection",
                    elapsedMs, validationTimeoutMs);
            case ALIVE -> log.debug("validated connection OK in {} ms", elapsedMs);
        }
        lastValidatedEpochMs = System.currentTimeMillis();
        return conn;
    }

    /**
     * Never declares a connection dead on one failed {@code isValid}: on a slow link a probe can time out on
     * a working connection, and replacing it closes the object a running snapshot still holds
     * (Popsink/data-plane#5814). A cheap statement, bounded by the same timeout, has to fail as well.
     */
    static Probe probe(Connection conn, int timeoutMs) {
        final int timeoutSeconds = (int) Math.max(1, TimeUnit.MILLISECONDS.toSeconds(timeoutMs + 999L));
        try {
            if (conn.isValid(timeoutSeconds)) {
                return Probe.ALIVE;
            }
        }
        catch (SQLException e) {
            log.debug("isValid threw, confirming with a statement", e);
        }
        Integer previousNetworkTimeout = null;
        try {
            try {
                previousNetworkTimeout = conn.getNetworkTimeout();
                // A half-dead socket can otherwise block the statement past any query timeout.
                conn.setNetworkTimeout(Runnable::run, timeoutMs);
            }
            catch (SQLException e) {
                previousNetworkTimeout = null;
                log.debug("network timeout not settable, confirming with the query timeout only", e);
            }
            try (Statement statement = conn.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                statement.execute(CONFIRM_DEAD_SQL);
            }
            return Probe.SLOW;
        }
        catch (SQLException e) {
            log.debug("confirming statement failed", e);
            return Probe.DEAD;
        }
        finally {
            if (previousNetworkTimeout != null) {
                try {
                    conn.setNetworkTimeout(Runnable::run, previousNetworkTimeout);
                }
                catch (SQLException e) {
                    log.debug("could not restore the network timeout", e);
                }
            }
        }
    }

    @Override
    protected Optional<ColumnEditor> readTableColumn(ResultSet columnMetadata, TableId tableId, ColumnNameFilter columnFilter) throws SQLException {

        final String columnName = columnMetadata.getString(4);
        if (columnFilter == null || columnFilter.matches(tableId.catalog(), tableId.schema(), tableId.table(), columnName)) {
            ColumnEditor column = Column.editor().name(columnName);
            column.type(columnMetadata.getString(6));
            column.length(columnMetadata.getInt(7));
            if (columnMetadata.getObject(9) != null) {
                column.scale(columnMetadata.getInt(9));
            }
            column.optional(isNullable(columnMetadata.getInt(11)));
            column.position(columnMetadata.getInt(17));
            column.autoIncremented("YES".equalsIgnoreCase(columnMetadata.getString(23)));
            String autogenerated = null;
            try {
                autogenerated = columnMetadata.getString(24);
            }
            catch (final SQLException e) {
                // ignore, some drivers don't have this index - e.g. Postgres
            }
            column.generated("YES".equalsIgnoreCase(autogenerated));

            column.nativeType(resolveNativeType(column.typeName()));
            column.jdbcType(resolveJdbcType(columnMetadata.getInt(5), column.nativeType()));

            // Allow implementation to make column changes if required before being added to table
            column = overrideColumn(column);
            column = untaggedText(column, tableId, untaggedColumns);

            // don't fetch defaults or we will send the default value when not set even though the database value is not set
            return Optional.of(column);
        }

        return Optional.empty();
    }

    public void setUntaggedColumns(UntaggedColumns untaggedColumns) {
        this.untaggedColumns = untaggedColumns;
    }

    /** An untagged column decided text is typed as text for the snapshot, as the journal path does. */
    static ColumnEditor untaggedText(ColumnEditor column, TableId tableId, UntaggedColumns untaggedColumns) {
        final String typeName = column.typeName();
        if (untaggedColumns == null || !JdbcFileDecoder.isBitData(typeName)) {
            return column;
        }
        final OptionalInt ccsid = untaggedColumns.textCcsid(tableId.schema(), tableId.table(), column.name());
        return ccsid.isPresent() ? UntaggedText.mark(column, typeName, ccsid.getAsInt()) : column;
    }

    @Override
    public Optional<Instant> getCurrentTimestamp() throws SQLException {
        return queryAndMap("values ( CURRENT TIMESTAMP )",
                rs -> rs.next() ? Optional.of(rs.getTimestamp(1).toInstant()) : Optional.empty());
    }

    @Override
    public String buildSelectWithRowLimits(TableId tableId, int limit, String projection,
                                           Optional<String> condition, Optional<String> additionalCondition, String orderBy,
                                           Optional<String> tableAlias) {
        // DB2 for i: hint an index-driven, first-n-rows plan so each incremental chunk
        // avoids materialising/sorting the whole table.
        return super.buildSelectWithRowLimits(tableId, limit, projection, condition,
                additionalCondition, orderBy, tableAlias) + " OPTIMIZE FOR " + limit + " ROWS";
    }

    @Override
    public String buildSelectPrimaryKeyBoundaries(TableId tableId, long size, String projection, String orderBy) {
        // DB2 for i: the blocking-snapshot chunk boundary probe orders by the chunk key (often
        // unindexed) with a large OFFSET. Without a hint the Predictive Query Governor estimates a
        // full sort and can reject the query with SQL0666 on large tables (issue #21). The probe
        // fetches a single boundary row, so OPTIMIZE FOR 1 ROW steers the optimizer toward a
        // first-row plan and keeps the estimate under QQRYTIMLMT. Mirrors the buildSelectWithRowLimits
        // hint used for incremental chunks above.
        return super.buildSelectPrimaryKeyBoundaries(tableId, size, projection, orderBy) + " OPTIMIZE FOR 1 ROW";
    }

    // Quote qualified name to handle special chars in table name
    public String getQualifiedTableName(TableId tableId) {
        return "\"" + tableId.schema() + "\".\"" + tableId.table() + "\"";
    }

}
