/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.commons.codec.binary.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querydsl.core.QueryException;
import com.querydsl.core.types.Expression;
import com.querydsl.core.types.ExpressionUtils;
import com.querydsl.core.types.OrderSpecifier;
import com.querydsl.core.types.Path;
import com.querydsl.core.types.Predicate;
import com.querydsl.core.types.SubQueryExpression;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.core.types.dsl.Wildcard;
import com.querydsl.sql.Configuration;
import com.querydsl.sql.RelationalPathBase;
import com.querydsl.sql.SQLBaseListener;
import com.querydsl.sql.SQLListenerContext;
import com.querydsl.sql.SQLQuery;
import com.querydsl.sql.SQLQueryFactory;
import com.querydsl.sql.dml.SQLDeleteClause;
import com.querydsl.sql.dml.SQLInsertClause;
import com.querydsl.sql.dml.SQLUpdateClause;

import io.jans.orm.TransactionCallback;
import io.jans.orm.exception.InvalidArgumentException;
import io.jans.orm.exception.MappingException;
import io.jans.orm.exception.operation.DeleteException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.exception.operation.EntryConvertationException;
import io.jans.orm.exception.operation.EntryNotFoundException;
import io.jans.orm.exception.operation.PersistenceException;
import io.jans.orm.exception.operation.MissingEntrySearchException;
import io.jans.orm.exception.operation.SearchException;
import io.jans.orm.extension.PersistenceExtension;
import io.jans.orm.model.AttributeData;
import io.jans.orm.model.AttributeDataModification;
import io.jans.orm.model.AttributeDataModification.AttributeModificationType;
import io.jans.orm.model.AttributeType;
import io.jans.orm.model.BatchOperation;
import io.jans.orm.model.EntryData;
import io.jans.orm.model.PagedResult;
import io.jans.orm.model.PasswordAttributeData;
import io.jans.orm.model.PersistenceMetadata;
import io.jans.orm.model.SearchProjection;
import io.jans.orm.model.SearchScope;
import io.jans.orm.operation.auth.PasswordEncryptionHelper;
import io.jans.orm.sql.impl.SqlBatchOperationWraper;
import io.jans.orm.sql.model.BatchInsert;
import io.jans.orm.sql.model.ConvertedExpression;
import io.jans.orm.sql.model.JsonString;
import io.jans.orm.sql.model.SearchReturnDataType;
import io.jans.orm.sql.model.TableMapping;
import io.jans.orm.sql.operation.SqlOperationService;
import io.jans.orm.sql.operation.SupportedDbType;
import io.jans.orm.sql.operation.watch.OperationDurationUtil;
import io.jans.orm.util.ArrayHelper;
import io.jans.orm.util.StringHelper;

/**
 * Base service which performs all supported SQL operations
 *
 * @author Yuriy Movchan Date: 12/22/2020
 */
public class SqlOperationServiceImpl implements SqlOperationService {

    private static final Logger LOG = LoggerFactory.getLogger(SqlOperationServiceImpl.class);

	private static final ObjectMapper JSON_OBJECT_MAPPER = new ObjectMapper();

    private Properties props;
    private SqlConnectionProvider connectionProvider;

	private boolean disableAttributeMapping = false;

	private SupportedDbType dbType;

	private PersistenceExtension persistenceExtension;

	private SQLQueryFactory sqlQueryFactory;

	private volatile Configuration transactionConfiguration;

	private final ThreadLocal<BoundTransaction> boundTransaction = new ThreadLocal<>();

	private String schemaName;

	private SqlAggregationQueryBuilder aggregationQueryBuilder;

	private Path<String> docAlias = ExpressionUtils.path(String.class, DOC_ALIAS);
	private Path<String> docInnerAlias = ExpressionUtils.path(String.class, DOC_INNER_ALIAS);

    @SuppressWarnings("unused")
    private SqlOperationServiceImpl() {
    }

    public SqlOperationServiceImpl(Properties props, SqlConnectionProvider connectionProvider) {
        this.props = props;
        this.connectionProvider = connectionProvider;
        init();
    }

	private void init() {
		this.sqlQueryFactory = connectionProvider.getSqlQueryFactory();
		this.schemaName = connectionProvider.getSchemaName();
		this.dbType = connectionProvider.getDbType();
		this.aggregationQueryBuilder = new SqlAggregationQueryBuilder(this);
	}

    @Override
    public SqlConnectionProvider getConnectionProvider() {
        return connectionProvider;
    }

	/**
	 * Query factory of the transaction bound to the calling thread, or the pooled (autocommit) factory.
	 */
	protected SQLQueryFactory queryFactory() {
		BoundTransaction transaction = boundTransaction.get();
		if (transaction != null) {
			return transaction.queryFactory;
		}

		return sqlQueryFactory;
	}

	@Override
	public boolean isInTransaction() {
		return boundTransaction.get() != null;
	}

	@Override
	public void runAfterCommit(Runnable action) {
		if (action == null) {
			return;
		}
		BoundTransaction bound = boundTransaction.get();
		if (bound == null) {
			action.run();
		} else {
			bound.afterCommit.add(action);
		}
	}

	private static void runAfterCommitActions(List<Runnable> actions) {
		for (Runnable action : actions) {
			try {
				action.run();
			} catch (RuntimeException ex) {
				LOG.error("After-commit action failed", ex);
			}
		}
	}

	@Override
	public <T> T executeInTransaction(TransactionCallback<T> callback) throws Exception {
		if (callback == null) {
			throw new InvalidArgumentException("Transaction callback is null");
		}

		BoundTransaction outer = boundTransaction.get();
		if (outer != null) {
			try {
				return callback.doInTransaction();
			} catch (Exception | Error ex) {
				outer.rollbackOnly = true;
				throw ex;
			}
		}

		Connection connection;
		try {
			connection = connectionProvider.getConnection();
		} catch (RuntimeException ex) {
			throw new PersistenceException("Failed to get connection for transaction", ex);
		}

		boolean restoreAutoCommit = false;
		boolean transactionStarted = false;
		boolean transactionFinished = false;
		Throwable failure = null;
		BoundTransaction bound = null;
		boolean committed = false;
		try {
			restoreAutoCommit = connection.getAutoCommit();
			connection.setAutoCommit(false);
			transactionStarted = true;

			// Without SQLCloseListener: the clauses must not close the transaction connection
			SQLQueryFactory transactionQueryFactory = new SQLQueryFactory(getTransactionConfiguration(), () -> connection);
			bound = new BoundTransaction(transactionQueryFactory);
			boundTransaction.set(bound);

			T result = callback.doInTransaction();

			// A failed statement aborts the transaction on some databases (PostgreSQL), whose COMMIT then rolls back silently
			if (bound.rollbackOnly) {
				throw new PersistenceException("Transaction is rollback-only: a database operation failed inside it");
			}

			connection.commit();
			transactionFinished = true;
			committed = true;

			return result;
		} catch (Exception | Error ex) {
			failure = ex;
			throw ex;
		} finally {
			boundTransaction.remove();
			if (transactionStarted && !transactionFinished) {
				transactionFinished = rollback(connection, failure);
			}
			// After a failed rollback the transaction state is unknown: leave it to the pool,
			// setAutoCommit(true) would commit an open transaction
			if (restoreAutoCommit && (!transactionStarted || transactionFinished)) {
				try {
					connection.setAutoCommit(true);
				} catch (SQLException ex) {
					LOG.error("Failed to restore auto commit after transaction", ex);
				}
			}
			try {
				connection.close();
			} catch (SQLException ex) {
				LOG.error("Failed to return connection to pool after transaction", ex);
			}
			if (committed) {
				runAfterCommitActions(bound.afterCommit);
			}
		}
	}

	private static final class BoundTransaction {
		private final SQLQueryFactory queryFactory;
		private final List<Runnable> afterCommit = new ArrayList<>();
		private boolean rollbackOnly;

		private BoundTransaction(SQLQueryFactory queryFactory) {
			this.queryFactory = queryFactory;
		}
	}

    @Override
    public boolean authenticate(String key, String password, String objectClass) throws SearchException {
        return authenticateImpl(key, password, objectClass);
    }

    private boolean authenticateImpl(String key, String password, String objectClass) throws SearchException {
        Instant startTime = OperationDurationUtil.instance().now();
        
        boolean result = false;
        if (password != null) {
	        try {
		        List<AttributeData> attributes = lookup(key, objectClass, USER_PASSWORD);

		        Object userPasswordObj = null;
		        for (AttributeData attribute : attributes) {
		        	if (StringHelper.equalsIgnoreCase(attribute.getName(), USER_PASSWORD)) {
		        		userPasswordObj = attribute.getValue();
		        	}
		        	
		        }
		
		        String userPassword = null;
		        if (userPasswordObj instanceof String) {
		            userPassword = (String) userPasswordObj;
		        }
		
		        if (userPassword != null) {
		        	if (persistenceExtension == null) {
			        	result = PasswordEncryptionHelper.compareCredentials(password, userPassword);
		        	} else {
		        		result = persistenceExtension.compareHashedPasswords(password, userPassword);
		        	}
		        }
	        } catch (EntryConvertationException ex) {
	        	throw new SearchException(String.format("Failed to get '%s' attribute", USER_PASSWORD), ex);
	        }
        }

        Duration duration = OperationDurationUtil.instance().duration(startTime);

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
        OperationDurationUtil.instance().logDebug("SQL operation: bind, duration: {}, table: {}, key: {}", duration, tableMapping.getTableName(), key);

        return result;
    }

    @Override
    public boolean addEntry(String key, String objectClass, Collection<AttributeData> attributes) throws DuplicateEntryException, PersistenceException {
        Instant startTime = OperationDurationUtil.instance().now();

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
        boolean result = addEntryImpl(tableMapping, key, attributes);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: add, duration: {}, table: {}, key: {}, attributes: {}", duration, tableMapping.getTableName(), key, getAttributeNames(attributes));
        
        return result;
    }

	private boolean addEntryImpl(TableMapping tableMapping, String key, Collection<AttributeData> attributes) throws PersistenceException {
		try {
			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
			SQLInsertClause sqlInsertQuery = queryFactory().insert(tableRelationalPath);

			appendInsertValues(sqlInsertQuery, tableMapping, attributes);

			long rowInserted = sqlInsertQuery.execute();

			return rowInserted == 1;
        } catch (QueryException ex) {
        	if (SqlBatchExceptionMapper.isUniqueViolation(ex)) {
        		String dn = getDnAttributeValue(attributes, key);
        		throw new DuplicateEntryException(dn, "Entry already exists: " + dn, ex);
        	}

            throw new PersistenceException("Failed to add entry", ex);
        }
	}

	private String getDnAttributeValue(Collection<AttributeData> attributes, String key) {
		for (AttributeData attribute : attributes) {
			if (StringHelper.equalsIgnoreCase(SqlOperationService.DN, attribute.getName()) && (attribute.getValue() != null)) {
				return attribute.getValue().toString();
			}
		}

		return key;
	}

	/**
	 * Adds the columns and converted values of one row to an insert clause. Shared by the
	 * autocommit insert and the batch insert so both convert values the same way.
	 */
	private void appendInsertValues(SQLInsertClause sqlInsertQuery, TableMapping tableMapping, Collection<AttributeData> attributes) throws PersistenceException {
		Map<String, AttributeType> columTypes = tableMapping.getColumTypes();

		for (AttributeData attribute : attributes) {
			AttributeType attributeType = getAttributeType(columTypes, attribute);
			if (attributeType == null) {
	            throw new PersistenceException(String.format("Failed to find attribute type for '%s'", attribute.getName()));
			}

			boolean multiValued = (attributeType != null) && isJsonColumn(tableMapping.getTableName(), attributeType.getType());

			if (multiValued || Boolean.TRUE.equals(attribute.getMultiValued())) {
				sqlInsertQuery.columns(Expressions.path(Object.class, attribute.getName()));
				sqlInsertQuery.values(convertValueToDbJson(attribute.getValues(), attribute.getJsonValue()));
			} else {
				sqlInsertQuery.columns(Expressions.stringPath(attribute.getName()));
				sqlInsertQuery.values(convertValueToDbColumn(tableMapping, attributeType, attribute.getValue()));
			}
		}
	}

	@Override
	public void addEntriesInTransaction(List<BatchInsert> inserts) throws DuplicateEntryException, PersistenceException {
		if ((inserts == null) || inserts.isEmpty()) {
			return;
		}
		if (inserts.size() > MAX_BATCH_INSERT_SIZE) {
			throw new InvalidArgumentException(String.format("Batch insert of %d entries exceeds the maximum of %d entries",
					inserts.size(), MAX_BATCH_INSERT_SIZE));
		}

		Instant startTime = OperationDurationUtil.instance().now();

		List<InsertGroup> groups = groupInserts(inserts);
		addEntriesInTransactionImpl(inserts, groups);

		Duration duration = OperationDurationUtil.instance().duration(startTime);
		OperationDurationUtil.instance().logDebug("SQL operation: add_batch, duration: {}, entries: {}, statements: {}", duration, inserts.size(), groups.size());
	}

	private void addEntriesInTransactionImpl(List<BatchInsert> inserts, List<InsertGroup> groups) throws PersistenceException {
		if (isInTransaction()) {
			// Join the transaction bound to this thread: its owner commits or rolls back
			InsertGroup currentGroup = null;
			try {
				for (InsertGroup group : groups) {
					currentGroup = group;
					executeInsertGroup(queryFactory(), inserts, group);
				}
			} catch (Exception ex) {
				// Earlier groups stay written on this connection: the owner must not commit a partial batch
				boundTransaction.get().rollbackOnly = true;
				int fromIndex = currentGroup == null ? 0 : currentGroup.fromIndex;
				int toIndex = currentGroup == null ? inserts.size() - 1 : currentGroup.toIndex;

				throw SqlBatchExceptionMapper.map(ex, inserts, fromIndex, toIndex);
			}
			return;
		}

		Connection connection;
		try {
			connection = connectionProvider.getConnection();
		} catch (RuntimeException ex) {
			throw new PersistenceException("Failed to get connection for batch insert", ex);
		}

		boolean restoreAutoCommit = false;
		boolean transactionStarted = false;
		boolean transactionFinished = false;
		Throwable failure = null;
		InsertGroup currentGroup = null;
		try {
			restoreAutoCommit = connection.getAutoCommit();
			connection.setAutoCommit(false);
			transactionStarted = true;

			// Without SQLCloseListener: the clauses must not close the transaction connection
			SQLQueryFactory transactionQueryFactory = new SQLQueryFactory(getTransactionConfiguration(), () -> connection);
			for (InsertGroup group : groups) {
				currentGroup = group;
				executeInsertGroup(transactionQueryFactory, inserts, group);
			}

			currentGroup = null;
			connection.commit();
			transactionFinished = true;
		} catch (Exception ex) {
			failure = ex;
			int fromIndex = currentGroup == null ? 0 : currentGroup.fromIndex;
			int toIndex = currentGroup == null ? inserts.size() - 1 : currentGroup.toIndex;

			throw SqlBatchExceptionMapper.map(ex, inserts, fromIndex, toIndex);
		} catch (Error ex) {
			failure = ex;
			throw ex;
		} finally {
			if (transactionStarted && !transactionFinished) {
				transactionFinished = rollback(connection, failure);
			}
			// After a failed rollback the transaction state is unknown: leave it to the pool,
			// setAutoCommit(true) would commit an open transaction
			if (restoreAutoCommit && (!transactionStarted || transactionFinished)) {
				try {
					connection.setAutoCommit(true);
				} catch (SQLException ex) {
					LOG.error("Failed to restore auto commit after batch insert", ex);
				}
			}
			try {
				connection.close();
			} catch (SQLException ex) {
				LOG.error("Failed to return connection to pool after batch insert", ex);
			}
		}
	}

	private void executeInsertGroup(SQLQueryFactory factory, List<BatchInsert> inserts, InsertGroup group) throws PersistenceException {
		RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(group.tableMapping);
		SQLInsertClause sqlInsertQuery = factory.insert(tableRelationalPath);
		for (int i = group.fromIndex; i <= group.toIndex; i++) {
			appendInsertValues(sqlInsertQuery, group.tableMapping, inserts.get(i).getAttributes());
			sqlInsertQuery.addBatch();
		}

		long rowsInserted = sqlInsertQuery.execute();
		int expectedRows = group.toIndex - group.fromIndex + 1;
		// Negative sum: the driver reports Statement.SUCCESS_NO_INFO for batch rows
		if ((rowsInserted >= 0) && (rowsInserted != expectedRows)) {
			throw new PersistenceException(String.format("Failed to add batch entries %d..%d: %d rows inserted instead of %d",
					group.fromIndex, group.toIndex, rowsInserted, expectedRows));
		}
	}

	private boolean rollback(Connection connection, Throwable failure) {
		try {
			connection.rollback();
			return true;
		} catch (SQLException ex) {
			LOG.error("Failed to roll back transaction", ex);
			if (failure != null) {
				failure.addSuppressed(ex);
			}
			return false;
		}
	}

	/*
	 * Group consecutive entries with the same table and the same columns. QueryDSL prepares one
	 * statement per distinct SQL text, so a group is one JDBC batch and list order is kept.
	 */
	private List<InsertGroup> groupInserts(List<BatchInsert> inserts) {
		List<InsertGroup> groups = new ArrayList<>();

		InsertGroup currentGroup = null;
		for (int i = 0; i < inserts.size(); i++) {
			BatchInsert insert = inserts.get(i);
			if (insert == null) {
				throw new MappingException(String.format("Batch entry %d is null", i));
			}

			TableMapping tableMapping = connectionProvider.getTableMappingByKey(insert.getKey(), insert.getObjectClass());
			List<String> columns = getAttributeNames(insert.getAttributes());

			if ((currentGroup != null) && StringHelper.equals(currentGroup.tableMapping.getTableName(), tableMapping.getTableName())
					&& currentGroup.columns.equals(columns)) {
				currentGroup.toIndex = i;
			} else {
				currentGroup = new InsertGroup(tableMapping, columns, i);
				groups.add(currentGroup);
			}
		}

		return groups;
	}

	private Configuration getTransactionConfiguration() {
		Configuration configuration = this.transactionConfiguration;
		if (configuration == null) {
			configuration = new Configuration(connectionProvider.getSqlTemplates());
			configuration.addListener(new SQLBaseListener() {
				@Override
				public void exception(SQLListenerContext context) {
					BoundTransaction bound = boundTransaction.get();
					if (bound != null) {
						bound.rollbackOnly = true;
					}
				}
			});
			this.transactionConfiguration = configuration;
		}

		return configuration;
	}

	private static final class InsertGroup {
		private final TableMapping tableMapping;
		private final List<String> columns;
		private final int fromIndex;
		private int toIndex;

		private InsertGroup(TableMapping tableMapping, List<String> columns, int fromIndex) {
			this.tableMapping = tableMapping;
			this.columns = columns;
			this.fromIndex = fromIndex;
			this.toIndex = fromIndex;
		}
	}

    @Override
    public boolean updateEntry(String key, String objectClass, List<AttributeDataModification> mods) throws UnsupportedOperationException, PersistenceException {
        Instant startTime = OperationDurationUtil.instance().now();
        
        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
        boolean result = updateEntryImpl(tableMapping, key, mods, null);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: modify, duration: {}, table: {}, key: {}, mods: {}", duration, tableMapping.getTableName(), key, describeModifications(mods));

        return result;
    }

	@Override
	public boolean updateEntryIfUnexpired(String key, String objectClass, List<AttributeDataModification> mods,
			String expirationAttribute) throws PersistenceException {
		TableMapping table = connectionProvider.getTableMappingByKey(key, objectClass);
		Predicate live = Expressions.dateTimePath(Date.class, expirationAttribute)
				.gt(Expressions.currentTimestamp());
		return updateEntryImpl(table, key, mods, live);
	}

	private boolean updateEntryImpl(TableMapping tableMapping, String key, List<AttributeDataModification> mods, Predicate condition) throws PersistenceException {
		try {
			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
			SQLUpdateClause sqlUpdateQuery = buildUpdateClause(tableMapping, tableRelationalPath, mods);

			Predicate whereExp = ExpressionUtils.eq(Expressions.stringPath(SqlOperationService.DOC_ID),
					Expressions.constant(key));

			return sqlUpdateQuery.where(ExpressionUtils.allOf(whereExp, condition)).execute() == 1;
        } catch (QueryException ex) {
            throw new PersistenceException("Failed to update entry", ex);
        }
	}

	@Override
	public boolean updateEntryWithVersion(String key, String objectClass, List<AttributeDataModification> mods,
			String versionAttributeName, Object expectedVersionValue) throws UnsupportedOperationException, PersistenceException {
        Instant startTime = OperationDurationUtil.instance().now();

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
        boolean result = updateEntryWithVersionImpl(tableMapping, key, mods, versionAttributeName, expectedVersionValue);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: modify_with_version, duration: {}, table: {}, key: {}, mods: {}", duration, tableMapping.getTableName(), key, describeModifications(mods));

        return result;
	}

	private boolean updateEntryWithVersionImpl(TableMapping tableMapping, String key, List<AttributeDataModification> mods,
			String versionAttributeName, Object expectedVersionValue) throws PersistenceException {
		try {
			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
			SQLUpdateClause sqlUpdateQuery = buildUpdateClause(tableMapping, tableRelationalPath, mods);

			Predicate docIdPredicate = ExpressionUtils.eq(Expressions.stringPath(SqlOperationService.DOC_ID),
					Expressions.constant(key));
			Path<Object> versionPath = Expressions.path(Object.class, versionAttributeName);
			Predicate versionPredicate = (expectedVersionValue == null) ? ExpressionUtils.isNull(versionPath)
					: ExpressionUtils.eq(versionPath, Expressions.constant(expectedVersionValue));
			Predicate whereExp = ExpressionUtils.allOf(docIdPredicate, versionPredicate);

			long rowInserted = sqlUpdateQuery.where(whereExp).execute();

			return rowInserted == 1;
        } catch (QueryException ex) {
            throw new PersistenceException("Failed to update entry", ex);
        }
	}

	/**
	 * Shared SET-clause builder for {@link #updateEntryImpl} and {@link #updateEntryWithVersionImpl} --
	 * only the WHERE predicate differs between a plain update and a versioned (CAS) one.
	 */
	private SQLUpdateClause buildUpdateClause(TableMapping tableMapping, RelationalPathBase<Object> tableRelationalPath,
			List<AttributeDataModification> mods) throws PersistenceException {
		Map<String, AttributeType> columTypes = tableMapping.getColumTypes();

		SQLUpdateClause sqlUpdateQuery = queryFactory().update(tableRelationalPath);

		for (AttributeDataModification attributeMod : mods) {
			AttributeData attribute = attributeMod.getAttribute();
			Path path = Expressions.stringPath(attribute.getName());

			AttributeType attributeType = getAttributeType(columTypes, attribute);
			if (attributeType == null) {
	            throw new PersistenceException(String.format("Failed to find attribute type for '%s'", attribute.getName()));
			}

			boolean multiValued = (attributeType != null) && isJsonColumn(tableMapping.getTableName(), attributeType.getType());

			AttributeModificationType type = attributeMod.getModificationType();
            if ((AttributeModificationType.ADD == type) || (AttributeModificationType.FORCE_UPDATE == type)) {
				if (multiValued || Boolean.TRUE.equals(attribute.getMultiValued())) {
					sqlUpdateQuery.set(path, convertValueToDbJson(attribute.getValues(), attribute.getJsonValue()));
				} else {
					sqlUpdateQuery.set(path, convertValueToDbColumn(tableMapping, attributeType, attribute.getValue()));
				}
            } else if (AttributeModificationType.REPLACE == type) {
				if (multiValued || Boolean.TRUE.equals(attribute.getMultiValued())) {
					sqlUpdateQuery.set(path, convertValueToDbJson(attribute.getValues(), attribute.getJsonValue()));
				} else {
					sqlUpdateQuery.set(path, convertValueToDbColumn(tableMapping, attributeType, attribute.getValue()));
				}
            } else if (AttributeModificationType.REMOVE == type) {
				sqlUpdateQuery.setNull(path);
            } else {
                throw new UnsupportedOperationException("Operation type '" + type + "' is not implemented");
            }
		}

		return sqlUpdateQuery;
	}

    @Override
    public boolean delete(String key, String objectClass) throws EntryNotFoundException {
        Instant startTime = OperationDurationUtil.instance().now();

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
        boolean result = deleteImpl(tableMapping, key);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: delete, duration: {}, table: {}, key: {}", duration, tableMapping.getTableName(), key);

        return result;
    }

	private boolean deleteImpl(TableMapping tableMapping, String key) throws EntryNotFoundException {
		try {
			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
			SQLDeleteClause sqlDeleteQuery = queryFactory().delete(tableRelationalPath);

			Predicate exp = ExpressionUtils.eq(Expressions.stringPath(SqlOperationService.DOC_ID), Expressions.constant(key));
			sqlDeleteQuery.where(exp);

			long rowDeleted = sqlDeleteQuery.execute();

			return rowDeleted == 1;
        } catch (QueryException ex) {
            throw new EntryNotFoundException("Failed to delete entry", ex);
        }
	}

    @Override
    public long delete(String key, String objectClass, ConvertedExpression expression, int count) throws DeleteException {
        Instant startTime = OperationDurationUtil.instance().now();

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);

    	long result = deleteImpl(tableMapping, expression, count);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: delete_search, duration: {}, table: {}, key: {}, expression: {}, count: {}", duration, tableMapping.getTableName(), key, expression, count);

        return result;
    }

    private long deleteImpl(TableMapping tableMapping, ConvertedExpression expression, int count) throws DeleteException {
		try {
			Predicate exp = (Predicate) expression.expression();
			SQLDeleteClause sqlDeleteQuery;

			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
			if ((count > 0) && (SupportedDbType.POSTGRESQL == connectionProvider.getDbType())) {
				// Workaround because PostgreSQL not supports limit in delete request

				// Inner query
				RelationalPathBase<Object> innerTableRelationalPath = new RelationalPathBase<>(Object.class, DOC_INNER_ALIAS, this.schemaName, tableMapping.getTableName());
				SubQueryExpression<String> sqlSelectQuery = queryFactory().select(Expressions.path(String.class, docInnerAlias, DOC_ID)).from(innerTableRelationalPath)
						.where(exp).limit(count);

				Predicate deleteExp = ExpressionUtils.in(Expressions.stringPath(DOC_ID), sqlSelectQuery);
				sqlDeleteQuery = queryFactory().delete(tableRelationalPath).where(deleteExp);
			} else {
				sqlDeleteQuery = queryFactory().delete(tableRelationalPath).where(exp);
				if (count > 0) {
					sqlDeleteQuery = sqlDeleteQuery.limit(count);
	            }
			}

			long rowDeleted = sqlDeleteQuery.execute();

			return rowDeleted;
        } catch (QueryException ex) {
            throw new DeleteException(String.format("Failed to delete entries. Expression: '%s'", expression.expression()), ex);
        }
	}

    @Override
    public boolean deleteRecursively(String key, String objectClass) throws EntryNotFoundException, SearchException {
        Instant startTime = OperationDurationUtil.instance().now();

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
        boolean result = deleteRecursivelyImpl(tableMapping, key);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: delete_tree, duration: {}, table: {}, key: {}", duration, tableMapping.getTableName(), key);

        return result;
    }

	private boolean deleteRecursivelyImpl(TableMapping tableMapping, String key) throws SearchException, EntryNotFoundException {
    	LOG.warn("Removing only base key without sub-tree. Table: {}, Key: {}", tableMapping.getTableName(), key);
    	return deleteImpl(tableMapping, key);
	}

    @Override
    public List<AttributeData> lookup(String key, String objectClass, String... attributes) throws SearchException, EntryConvertationException {
        Instant startTime = OperationDurationUtil.instance().now();
        
    	TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);

    	List<AttributeData> result = lookupImpl(tableMapping, key, attributes);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: lookup, duration: {}, table: {}, key: {}, attributes: {}", duration, tableMapping.getTableName(), key, attributes);

        return result;
    }

	private List<AttributeData> lookupImpl(TableMapping tableMapping, String key, String... attributes) throws SearchException, EntryConvertationException {
		try {
			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);

			Predicate whereExp = ExpressionUtils.eq(Expressions.stringPath(SqlOperationService.DOC_ID),
					Expressions.constant(key));
			validateSelectAttributes(tableMapping, attributes);
			Expression<?> attributesExp = buildSelectAttributes(attributes);

			SQLQuery<?> sqlSelectQuery = queryFactory().select(attributesExp).from(tableRelationalPath)
					.where(whereExp).limit(1);
			
			try (ResultSet resultSet = sqlSelectQuery.getResults();) {
				List<AttributeData> result = getAttributeDataList(tableMapping, resultSet, true);
				if (result != null) {
					return result;
				}
			}
		} catch (SQLException | QueryException ex) {
			throw new SearchException(String.format("Failed to lookup query by key: '%s'", key), ex);
		}

		throw new MissingEntrySearchException(String.format("Failed to lookup entry by key: '%s'", key));
	}

	@Override
	public List<AttributeData> lookupForUpdate(String key, String objectClass, String... attributes) throws SearchException, EntryConvertationException {
		if (!isInTransaction()) {
			throw new IllegalStateException("SELECT ... FOR UPDATE requires an active transaction");
		}

		Instant startTime = OperationDurationUtil.instance().now();

		TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
		List<AttributeData> result;
		try {
			RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);

			Predicate whereExp = ExpressionUtils.eq(Expressions.stringPath(SqlOperationService.DOC_ID),
					Expressions.constant(key));
			validateSelectAttributes(tableMapping, attributes);
			Expression<?> attributesExp = buildSelectAttributes(attributes);

			SQLQuery<?> sqlSelectQuery = queryFactory().select(attributesExp).from(tableRelationalPath)
					.where(whereExp).limit(1).forUpdate();

			try (ResultSet resultSet = sqlSelectQuery.getResults();) {
				result = getAttributeDataList(tableMapping, resultSet, true);
			}
		} catch (SQLException | QueryException ex) {
			throw new SearchException(String.format("Failed to lookup for update by key: '%s'", key), ex);
		}

		Duration duration = OperationDurationUtil.instance().duration(startTime);
		OperationDurationUtil.instance().logDebug("SQL operation: lookup_for_update, duration: {}, table: {}, key: {}", duration, tableMapping.getTableName(), key);

		return result;
	}

	@Override
	public Map<String, List<AttributeData>> lookupByKeys(String objectClass, Collection<String> keys, String... attributes)
			throws SearchException, EntryConvertationException {
		Instant startTime = OperationDurationUtil.instance().now();

		Map<String, TableMapping> tableMappings = new LinkedHashMap<>();
		Map<String, List<String>> keysByTable = new LinkedHashMap<>();
		for (String key : keys) {
			TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
			tableMappings.putIfAbsent(tableMapping.getTableName(), tableMapping);
			keysByTable.computeIfAbsent(tableMapping.getTableName(), tableName -> new ArrayList<>()).add(key);
		}

		Map<String, List<AttributeData>> result = new HashMap<>();
		for (Map.Entry<String, List<String>> tableKeys : keysByTable.entrySet()) {
			lookupByKeysImpl(tableMappings.get(tableKeys.getKey()), tableKeys.getValue(), result, attributes);
		}

		Duration duration = OperationDurationUtil.instance().duration(startTime);
		OperationDurationUtil.instance().logDebug("SQL operation: lookup_by_keys, duration: {}, tables: {}, keys: {}, found: {}, attributes: {}",
				duration, keysByTable.keySet(), keys.size(), result.size(), attributes);

		return result;
	}

	private void lookupByKeysImpl(TableMapping tableMapping, List<String> keys, Map<String, List<AttributeData>> result,
			String... attributes) throws SearchException, EntryConvertationException {
		RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
		validateSelectAttributes(tableMapping, attributes);
		Expression<?> attributesExp = buildSelectAttributes(attributes);

		for (int start = 0; start < keys.size(); start += LOOKUP_BY_KEYS_CHUNK_SIZE) {
			List<String> chunkKeys = keys.subList(start, Math.min(start + LOOKUP_BY_KEYS_CHUNK_SIZE, keys.size()));
			Predicate whereExp = ExpressionUtils.in(Expressions.stringPath(SqlOperationService.DOC_ID), chunkKeys);

			try {
				SQLQuery<?> sqlSelectQuery = queryFactory().select(attributesExp).from(tableRelationalPath).where(whereExp);
				try (ResultSet resultSet = sqlSelectQuery.getResults()) {
					while (resultSet.next()) {
						String docId = resultSet.getString(SqlOperationService.DOC_ID);
						result.put(docId, readAttributeDataRow(tableMapping, resultSet, true));
					}
				}
			} catch (SQLException | QueryException ex) {
				throw new SearchException(String.format("Failed to lookup entries by %d keys in table '%s'", chunkKeys.size(),
						tableMapping.getTableName()), ex);
			}
		}
	}

	@Override
    public <O> PagedResult<EntryData> search(String key, String objectClass, ConvertedExpression expression, SearchScope scope, String[] attributes, OrderSpecifier<?>[] orderBy,
                                              SqlBatchOperationWraper<O> batchOperationWraper, SearchReturnDataType returnDataType, int start, int count, int pageSize) throws SearchException {
        Instant startTime = OperationDurationUtil.instance().now();

        TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);

        PagedResult<EntryData> result = searchImpl(tableMapping, key, expression, scope, attributes, orderBy, batchOperationWraper,
						returnDataType, start, count, pageSize);

        Duration duration = OperationDurationUtil.instance().duration(startTime);
        OperationDurationUtil.instance().logDebug("SQL operation: search, duration: {}, table: {}, key: {}, expression: {}, scope: {}, attributes: {}, orderBy: {}, batchOperationWraper: {}, returnDataType: {}, start: {}, count: {}, pageSize: {}", duration, tableMapping.getTableName(), key, expression, scope, attributes, orderBy, batchOperationWraper, returnDataType, start, count, pageSize);

        return result;
	}

	private <O> PagedResult<EntryData> searchImpl(TableMapping tableMapping, String key, ConvertedExpression expression, SearchScope scope, String[] attributes, OrderSpecifier<?>[] orderBy,
            SqlBatchOperationWraper<O> batchOperationWraper, SearchReturnDataType returnDataType, int start, int count, int pageSize) throws SearchException {
        BatchOperation<O> batchOperation = null;
        if (batchOperationWraper != null) {
            batchOperation = (BatchOperation<O>) batchOperationWraper.getBatchOperation();
        }

        RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);

		validateSelectAttributes(tableMapping, attributes);
		validateOrderBy(tableMapping, orderBy);
		Expression<?> attributesExp = buildSelectAttributes(attributes);

        List<EntryData> searchResultList = new LinkedList<EntryData>();

        String queryStr = null;
        if ((SearchReturnDataType.SEARCH == returnDataType) || (SearchReturnDataType.SEARCH_COUNT == returnDataType)) {
        	List<EntryData> lastResult = null;
	        if (pageSize > 0) {
	            boolean collectSearchResult;
	
	            SQLQuery<?> query;
	            int currentLimit;
	    		try {
	                int resultCount = 0;
	                int lastCountRows = 0;
	                do {
	                    currentLimit = pageSize;
	                    if (count > 0) {
	                        currentLimit = Math.min(pageSize, count - resultCount);
	                    }
	
	                    // Build new query for every iteration. SQLQuery can't be executed
                    // second time because it releases connection after getResults() call
                    query = buildBaseSearchQuery(tableRelationalPath, attributesExp, expression, orderBy)
                    		.limit(currentLimit).offset(start + resultCount);

	                    queryStr = query.getSQL().getSQL();
	                    LOG.debug("Executing query: '" + queryStr + "'");

	                    try (ResultSet resultSet = query.getResults()) {
	                        lastResult = getEntryDataList(tableMapping, resultSet);
	                    }

		    			lastCountRows = lastResult.size();
		    			
	                    collectSearchResult = true;
	                    if (batchOperation != null) {
	                        collectSearchResult = batchOperation.collectSearchResult(lastCountRows);
	                    }
	                    if (collectSearchResult) {
	                        searchResultList.addAll(lastResult);
	                    }
	
	                    if (batchOperation != null) {
	                        List<O> entries = batchOperationWraper.createEntities(lastResult);
	                        batchOperation.performAction(entries);
	                    }
	
	                    resultCount += lastCountRows;
	
	                    if (((count > 0) && (resultCount >= count)) || (lastCountRows < currentLimit)) {
	                        break;
	                    }
	                } while (lastCountRows > 0);
        		} catch (QueryException ex) {
        			throw new SearchException(String.format("Failed to build search entries query. Key: '%s', expression: '%s'", key, expression.expression()), ex);
	    		} catch (SQLException | EntryConvertationException ex) {
	    			throw new SearchException(String.format("Failed to execute query '%s'  with key: '%s'", queryStr, key), ex);
	    		}
	        } else {
	    		try {
	                SQLQuery<?> query = buildBaseSearchQuery(tableRelationalPath, attributesExp, expression, orderBy);
	                if (count > 0) {
	                    query = query.limit(count);
	                }
	                if (start > 0) {
	                    query = query.offset(start);
	                }
	
                    queryStr = query.getSQL().getSQL();

                    LOG.debug("Execution query: '" + queryStr + "'");

                    try (ResultSet resultSet = query.getResults()) {
		    			lastResult = getEntryDataList(tableMapping, resultSet);
		    			searchResultList.addAll(lastResult);
                    }
        		} catch (QueryException ex) {
        			String sqlExpression = queryStr;
        			if (StringHelper.isNotEmpty(sqlExpression)) {
        				sqlExpression = expression.expression().toString();
        			}
					throw new SearchException(String.format("Failed to build search entries query. Key: '%s', expression: '%s'", key, sqlExpression), ex);
	            } catch (SQLException | EntryConvertationException ex) {
	                throw new SearchException("Failed to search entries. Query: '" + queryStr + "'", ex);
	            }
	        }
        }

        PagedResult<EntryData> result = new PagedResult<EntryData>();
        result.setEntries(searchResultList);
        result.setEntriesCount(searchResultList.size());
        result.setStart(start);

        if ((SearchReturnDataType.COUNT == returnDataType) || (SearchReturnDataType.SEARCH_COUNT == returnDataType)) {
    		SQLQuery<?> sqlCountSelectQuery;
    		if (expression == null) {
    			sqlCountSelectQuery = queryFactory().select(Expressions.as(ExpressionUtils.count(Wildcard.all), "TOTAL")).from(tableRelationalPath);
    		} else {
    			Predicate whereExp = (Predicate) expression.expression();
    			sqlCountSelectQuery = queryFactory().select(Expressions.as(ExpressionUtils.count(Wildcard.all), "TOTAL")).from(tableRelationalPath).where(whereExp);
    		}

    		try {
                queryStr = sqlCountSelectQuery.getSQL().getSQL();
                LOG.debug("Calculating count. Execution query: '" + queryStr + "'");

                try (ResultSet countResult = sqlCountSelectQuery.getResults()) {
                	if (!countResult.next()) {
                        throw new SearchException("Failed to calculate count entries. Query: '" + queryStr + "'");
                	}

                	result.setTotalEntriesCount(countResult.getInt("TOTAL"));
                }
    		} catch (QueryException ex) {
    			throw new SearchException(String.format("Failed to build count search entries query. Key: '%s', expression: '%s'", key, expression.expression()), ex);
            } catch (SQLException ex) {
                throw new SearchException("Failed to calculate count entries. Query: '" + queryStr + "'", ex);
            }
        }

        return result;
    }

	@Override
	public PagedResult<EntryData> searchAggregated(String key, String objectClass, ConvertedExpression expression,
			SearchProjection projection, SearchReturnDataType returnDataType, int start, int count) throws SearchException {
		Instant startTime = OperationDurationUtil.instance().now();

		TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);

		PagedResult<EntryData> result = searchAggregatedImpl(tableMapping, key, expression, projection, returnDataType, start, count);

		Duration duration = OperationDurationUtil.instance().duration(startTime);
		OperationDurationUtil.instance().logDebug("SQL operation: search_aggregated, duration: {}, table: {}, key: {}, expression: {}, projection: {}, returnDataType: {}, start: {}, count: {}",
				duration, tableMapping.getTableName(), key, expression, projection, returnDataType, start, count);

		return result;
	}

	private PagedResult<EntryData> searchAggregatedImpl(TableMapping tableMapping, String key, ConvertedExpression expression,
			SearchProjection projection, SearchReturnDataType returnDataType, int start, int count) throws SearchException {
		RelationalPathBase<Object> tableRelationalPath = buildTableRelationalPath(tableMapping);
		SqlAggregationQueryBuilder.Result queryParts = aggregationQueryBuilder.build(tableMapping, projection);
		Predicate whereExp = (expression == null) ? null : (Predicate) expression.expression();

		PagedResult<EntryData> result = new PagedResult<EntryData>();
		result.setStart(start);
		result.setEntries(new LinkedList<EntryData>());

		String queryStr = null;

		// Count of groups first: SQLQuery is mutable, so the count subquery must never
		// be derived from the row query after limit/offset are applied
		if ((SearchReturnDataType.COUNT == returnDataType) || (SearchReturnDataType.SEARCH_COUNT == returnDataType)) {
			SQLQuery<?> innerQuery = queryFactory().select(queryParts.selectExpression()).from(tableRelationalPath);
			if (whereExp != null) {
				innerQuery = innerQuery.where(whereExp);
			}
			if (projection.isDistinct()) {
				innerQuery = innerQuery.distinct();
			} else {
				innerQuery = innerQuery.groupBy(queryParts.getGroupBy());
			}

			// Flat COUNT(*) over a grouped query returns per-group counts; wrap in a derived table instead
			SQLQuery<?> countQuery = queryFactory().select(Expressions.as(ExpressionUtils.count(Wildcard.all), "TOTAL"))
					.from(innerQuery, docInnerAlias);

			try {
				queryStr = countQuery.getSQL().getSQL();
				LOG.debug("Calculating groups count. Execution query: '" + queryStr + "'");

				try (ResultSet countResult = countQuery.getResults()) {
					if (!countResult.next()) {
						throw new SearchException("Failed to calculate count of groups. Query: '" + queryStr + "'");
					}

					result.setTotalEntriesCount(countResult.getInt("TOTAL"));
				}
			} catch (QueryException ex) {
				throw new SearchException(String.format("Failed to build count groups query. Key: '%s', projection: '%s'", key, projection), ex);
			} catch (SQLException ex) {
				throw new SearchException("Failed to calculate count of groups. Query: '" + queryStr + "'", ex);
			}
		}

		if ((SearchReturnDataType.SEARCH == returnDataType) || (SearchReturnDataType.SEARCH_COUNT == returnDataType)) {
			SQLQuery<?> query = queryFactory().select(queryParts.selectExpression()).from(tableRelationalPath);
			if (whereExp != null) {
				query = query.where(whereExp);
			}
			if (projection.isDistinct()) {
				query = query.distinct();
			} else {
				query = query.groupBy(queryParts.getGroupBy());
			}
			query = query.orderBy(queryParts.getOrderBy());
			if (count > 0) {
				query = query.limit(count);
			}
			if (start > 0) {
				query = query.offset(start);
			}

			try {
				queryStr = query.getSQL().getSQL();
				LOG.debug("Executing aggregated query: '" + queryStr + "'");

				try (ResultSet resultSet = query.getResults()) {
					List<EntryData> entries = getEntryDataList(tableMapping, resultSet);
					result.setEntries(entries);
					result.setEntriesCount(entries.size());
				}
			} catch (QueryException ex) {
				throw new SearchException(String.format("Failed to build aggregated query. Key: '%s', projection: '%s'", key, projection), ex);
			} catch (SQLException | EntryConvertationException ex) {
				throw new SearchException("Failed to search groups. Query: '" + queryStr + "'", ex);
			}
		}

		return result;
	}

	public String[] createStoragePassword(String[] passwords, AttributeData attributeData) {
        if (ArrayHelper.isEmpty(passwords)) {
            return passwords;
        }

    	boolean isSkipHashed = (attributeData instanceof PasswordAttributeData) && ((PasswordAttributeData) attributeData).isSkipHashed();

        String[] results = new String[passwords.length];
        for (int i = 0; i < passwords.length; i++) {
			if (isSkipHashed && isPreHashedPassword(passwords[i])) {
				// Skip password hashing only if password has prefix {alg} and defined with @Password(skipHashed = false)
				results[i] = passwords[i];
				continue;
			}

			if (persistenceExtension == null) {
				results[i] = PasswordEncryptionHelper.createStoragePassword(passwords[i], connectionProvider.getPasswordEncryptionMethod());
			} else {
				results[i] = persistenceExtension.createHashedPassword(passwords[i]);
			}
        }

        return results;
    }

    private List<AttributeData> getAttributeDataList(TableMapping tableMapping, ResultSet resultSet, boolean skipDn) throws EntryConvertationException {
        try {
            if (resultSet == null) {
                throw new EntryConvertationException("Lookup returned no result set");
            }

            if (!resultSet.next()) {
            	return null;
            }

            return readAttributeDataRow(tableMapping, resultSet, skipDn);
        } catch (SQLException ex) {
        	throw new EntryConvertationException("Failed to convert entry!", ex);
        }
    }

    /*
     * Converts the current row of the result set
     */
    private List<AttributeData> readAttributeDataRow(TableMapping tableMapping, ResultSet resultSet, boolean skipDn) throws EntryConvertationException {
        try {
            List<AttributeData> result = new ArrayList<AttributeData>();
	        int columnsCount = resultSet.getMetaData().getColumnCount();
	        for (int i = 1; i <= columnsCount; i++) {
	        	ResultSetMetaData metaData = resultSet.getMetaData();
	        	String shortAttributeName = metaData.getColumnName(i);
	        	String columnTypeName = metaData.getColumnTypeName(i).toLowerCase();
	        	boolean isNullable = metaData.isNullable(i) == ResultSetMetaData.columnNullable;

	        	Object attributeObject = resultSet.getObject(shortAttributeName);

	        	if (SqlOperationService.DOC_ID.equalsIgnoreCase(shortAttributeName) ||
	        		SqlOperationService.ID.equalsIgnoreCase(shortAttributeName)) {
	        		// Skip internal attributes 
	        		continue;
	        	}

	        	if (skipDn && SqlOperationService.DN.equalsIgnoreCase(shortAttributeName)) {
	        		// Skip DN attribute 
	        		continue;
	        	}

	        	String attributeName = fromInternalAttribute(tableMapping.getTableName(), shortAttributeName);
	
	        	Boolean multiValued = Boolean.FALSE;
	            Object[] attributeValueObjects;
	            if (attributeObject == null) {
	                attributeValueObjects = NO_OBJECTS;
	                if (isNullable) {
	                	// Ignore columns with default NULL values
	                	continue;
	                }
	            } else {
	            	if (isJsonColumn(tableMapping.getTableName(), columnTypeName)) {
	            		attributeValueObjects = convertDbJsonToValue(attributeObject.toString());
	            		multiValued = Boolean.TRUE;
	            	} else if (attributeObject instanceof Integer) {
						int columnType = resultSet.getMetaData().getColumnType(i);
						if (columnType == java.sql.Types.SMALLINT) {
							if (attributeObject.equals(0)) {
								attributeObject = Boolean.FALSE;
							} else if (attributeObject.equals(1)) {
								attributeObject = Boolean.TRUE;
							}
						}

						attributeValueObjects = new Object[] { attributeObject };
					} else if ((attributeObject instanceof Boolean) || (attributeObject instanceof Long)) {
						attributeValueObjects = new Object[] { attributeObject };
					} else if (attributeObject instanceof String) {
						Object value = attributeObject.toString();
						Date dateValue = decodeTime(attributeObject.toString(), true);
						if (dateValue != null) {
							value = dateValue;
						}

						attributeValueObjects = new Object[] { value };
					} else if (attributeObject instanceof byte[]) {
						// Binary column. Pass raw binary value without base64 conversion
						attributeValueObjects = new Object[] { attributeObject };
					} else if (attributeObject instanceof java.sql.Blob) {
						java.sql.Blob blobValue = (java.sql.Blob) attributeObject;
						attributeValueObjects = new Object[] { blobValue.getBytes(1, (int) blobValue.length()) };
					} else if (attributeObject instanceof Timestamp) {
						attributeValueObjects = new Object[] {
								new java.util.Date(((Timestamp) attributeObject).getTime()) };
					} else if (attributeObject instanceof LocalDateTime) {
						attributeValueObjects = new Object[] {
								new java.util.Date(Timestamp.valueOf((LocalDateTime) attributeObject).getTime()) };
					} else if (attributeObject instanceof BigInteger) {
						// SUM/COUNT results on PostgreSQL
						attributeValueObjects = new Object[] { ((BigInteger) attributeObject).longValue() };
					} else if (attributeObject instanceof BigDecimal) {
						// SUM/AVG results on MySQL/MariaDB and AVG on PostgreSQL
						BigDecimal attributeDecimal = (BigDecimal) attributeObject;
						Object numberValue;
						try {
							numberValue = attributeDecimal.longValueExact();
						} catch (ArithmeticException ex) {
							numberValue = attributeDecimal.doubleValue();
						}
						attributeValueObjects = new Object[] { numberValue };
					} else {
						Object value = attributeObject.toString();
						attributeValueObjects = new Object[] { value };
					}
	            }
	            
	            unescapeValues(attributeValueObjects);
	
	            AttributeData tmpAttribute = new AttributeData(attributeName, attributeValueObjects, multiValued);
	            if (multiValued != null) {
	            	tmpAttribute.setMultiValued(multiValued);
	            }
	            result.add(tmpAttribute);
	        }

	        return result;
        } catch (SQLException ex) {
        	throw new EntryConvertationException("Failed to convert entry!", ex);
        }
    }

    private List<EntryData> getEntryDataList(TableMapping tableMapping, ResultSet resultSet) throws EntryConvertationException, SQLException {
    	List<EntryData> entryDataList = new LinkedList<>();

    	while (!resultSet.isLast()) {
    		List<AttributeData> attributeDataList = getAttributeDataList(tableMapping, resultSet, false);
    		if (attributeDataList == null) {
    			break;
    		}

    		EntryData entryData = new EntryData(attributeDataList);
    		entryDataList.add(entryData);
    	}

    	return entryDataList;
	}

    @Override
    public boolean isBinaryAttribute(String attribute) {
        return this.connectionProvider.isBinaryAttribute(attribute);
    }

    @Override
    public boolean isCertificateAttribute(String attribute) {
        return this.connectionProvider.isCertificateAttribute(attribute);
    }

    public boolean isDisableAttributeMapping() {
		return disableAttributeMapping;
	}

	@Override
    public boolean destroy() {
        boolean result = true;

        if (connectionProvider != null) {
            try {
                connectionProvider.destroy();
            } catch (Exception ex) {
                LOG.error("Failed to destroy provider correctly");
                result = false;
            }
        }

        return result;
    }

    @Override
    public boolean isConnected() {
        return connectionProvider.isConnected();
    }

    @Override
    public Connection getConnection() {
        return connectionProvider.getConnection();
    }

    @Override
    public DatabaseMetaData getMetadata() {
        return connectionProvider.getDatabaseMetaData();
    }

	@Override
	public TableMapping getTabeMapping(String key, String objectClass) {
    	TableMapping tableMapping = connectionProvider.getTableMappingByKey(key, objectClass);
    	
    	return tableMapping;
	}

	@Override
	public void setPersistenceExtension(PersistenceExtension persistenceExtension) {
		this.persistenceExtension = persistenceExtension;
	}

	@Override
	public boolean isSupportObjectClass(String objectClass) {
		return true;
	}

	private void validateSelectAttributes(TableMapping tableMapping, String ... attributes) throws SearchException {
		if (ArrayHelper.isEmpty(attributes) || ((attributes.length == 1) && StringHelper.isEmpty(attributes[0]))) {
			return;
		}

		for (String attribute : attributes) {
			validateColumnName(tableMapping, attribute);
		}
	}

	private void validateOrderBy(TableMapping tableMapping, OrderSpecifier<?>[] orderBy) throws SearchException {
		if (orderBy == null) {
			return;
		}

		for (OrderSpecifier<?> orderSpecifier : orderBy) {
			Expression<?> target = orderSpecifier.getTarget();
			if (!(target instanceof Path)) {
				throw new SearchException(String.format("Unsupported order by expression '%s'", target));
			}
			validateColumnName(tableMapping, ((Path<?>) target).getMetadata().getName());
		}
	}

	private void validateColumnName(TableMapping tableMapping, String columnName) throws SearchException {
		Map<String, AttributeType> columTypes = tableMapping.getColumTypes();
		if ((columnName == null) || (columTypes == null) || !columTypes.containsKey(columnName.toLowerCase())) {
			throw new SearchException(String.format("Column '%s' is undefined", columnName));
		}
	}

	private Expression<?> buildSelectAttributes(String ... attributes) {
		if (ArrayHelper.isEmpty(attributes)) {
			return Expressions.list(Wildcard.all, Expressions.path(Object.class, docAlias, DOC_ID));
		} else if ((attributes.length == 1) && StringHelper.isEmpty(attributes[0])) {
        	// Compatibility with base persistence layer when application pass filter new String[] { "" }
			return Expressions.list(Expressions.path(Object.class, docAlias, DN), Expressions.path(Object.class, docAlias, DOC_ID));
		}
		
		List<Expression<?>> expresisons = new ArrayList<Expression<?>>(attributes.length + 2);
		
        boolean hasDn = false;
		for (String attribute : attributes) {
			expresisons.add(Expressions.path(Object.class, docAlias, attribute));

			hasDn |= StringHelper.equals(attribute, DN);
		}

		if (!hasDn) {
			expresisons.add(Expressions.path(Object.class, docAlias, DN));
		}

		expresisons.add(Expressions.path(Object.class, docAlias, DOC_ID));

		return Expressions.list(expresisons.toArray(new Expression<?>[0]));
	}

	private SQLQuery<?> buildBaseSearchQuery(RelationalPathBase<Object> tableRelationalPath, Expression<?> attributesExp,
			ConvertedExpression expression, OrderSpecifier<?>[] orderBy) {
		SQLQuery<?> sqlSelectQuery;
		if (expression == null) {
			sqlSelectQuery = queryFactory().select(attributesExp).from(tableRelationalPath);
		} else {
			Predicate whereExp = (Predicate) expression.expression();
			sqlSelectQuery = queryFactory().select(attributesExp).from(tableRelationalPath).where(whereExp);
		}

		if (orderBy != null) {
			sqlSelectQuery = sqlSelectQuery.orderBy(orderBy);
		}

		return sqlSelectQuery;
	}

	private RelationalPathBase<Object> buildTableRelationalPath(TableMapping tableMapping) {
		RelationalPathBase<Object> tableRelationalPath = new RelationalPathBase<>(Object.class, DOC_ALIAS, this.schemaName, tableMapping.getTableName());

		return tableRelationalPath;
	}

	@Override
	public String escapeValue(String value) {
//		return StringHelper.escapeJson(value);
		return value;
	}

	@Override
	public void escapeValues(Object[] realValues) {
//		for (int i = 0; i < realValues.length; i++) {
//        	if (realValues[i] instanceof String) {
//        		realValues[i] = StringHelper.escapeJson(realValues[i]);
//        	}
//        }
	}

	@Override
	public String unescapeValue(String value) {
//		return StringHelper.unescapeJson(value);
		return value;
	}

	@Override
	public void unescapeValues(Object[] realValues) {
//		for (int i = 0; i < realValues.length; i++) {
//        	if (realValues[i] instanceof String) {
//        		realValues[i] = StringHelper.unescapeJson(realValues[i]);
//        	}
//        }
	}

	@Override
	public String toInternalAttribute(String objectClass, String attributeName) {
		Map<String, AttributeType> columTypes = connectionProvider.getTableColumnsMap().get(StringHelper.toLowerCase(objectClass));
		if (columTypes == null) {
			return attributeName;
		}
		
		AttributeType realColumnName = columTypes.get(StringHelper.toLowerCase(attributeName));
		if (realColumnName == null) {
			return attributeName;
		}
		
		if (realColumnName.getDefName() == null) {
			return attributeName;
		}
		
		return realColumnName.getDefName();
//		if (isDisableAttributeMapping()) {
//			return attributeName;
//		}
//
//		return KeyShortcuter.shortcut(attributeName);
	}

	@Override
	public String[] toInternalAttributes(String objectClass, String[] attributeNames) {
		return attributeNames;
//		if (isDisableAttributeMapping() || ArrayHelper.isEmpty(attributeNames)) {
//			return attributeNames;
//		}
//		
//		String[] resultAttributeNames = new String[attributeNames.length];
//		
//		for (int i = 0; i < attributeNames.length; i++) {
//			resultAttributeNames[i] = KeyShortcuter.shortcut(attributeNames[i]);
//		}
//		
//		return resultAttributeNames;
	}

	@Override
	public String fromInternalAttribute(String objectClass, String internalAttributeName) {
		return internalAttributeName;
//		if (isDisableAttributeMapping()) {
//			return internalAttributeName;
//		}
//
//		return KeyShortcuter.fromShortcut(internalAttributeName);
	}

	@Override
	public String[] fromInternalAttributes(String objectClass, String[] internalAttributeNames) {
		return internalAttributeNames;
//		if (isDisableAttributeMapping() || ArrayHelper.isEmpty(internalAttributeNames)) {
//			return internalAttributeNames;
//		}
//		
//		String[] resultAttributeNames = new String[internalAttributeNames.length];
//		
//		for (int i = 0; i < internalAttributeNames.length; i++) {
//			resultAttributeNames[i] = KeyShortcuter.fromShortcut(internalAttributeNames[i]);
//		}
//		
//		return resultAttributeNames;
	}

	@Override
    public String encodeTime(Date date) {
        if (date == null) {
            return null;
        }

        SimpleDateFormat jsonDateFormat = new SimpleDateFormat(SqlOperationService.SQL_DATA_FORMAT);
        return jsonDateFormat.format(date);
    }

    @Override
    public Date decodeTime(String date, boolean silent) {
        if (StringHelper.isEmpty(date)) {
            return null;
        }

        // Add ending Z if necessary
        String dateZ;
        if (connectionProvider.isDisableTimeZone()) {
        	dateZ = date.endsWith("Z") ? date.substring(0, date.length() - 1) : date;
        } else {
        	dateZ = date.endsWith("Z") ? date : date + "Z";
        }
        try {
            return new Date(Instant.parse(dateZ).toEpochMilli());
        } catch (DateTimeParseException ex) {
	        try {
	            SimpleDateFormat jsonDateFormat = new SimpleDateFormat(SqlOperationService.SQL_DATA_FORMAT);
	            return jsonDateFormat.parse(date);
	        } catch (ParseException ex2) {
	        	if (!silent) {
		            LOG.error("Failed to decode generalized time '{}'", date, ex2);
	        	}
	
	        	return null;
	        }
        }
    }

	private Object convertValueToDbJson(Object propertyValue, Boolean jsonValue) {
		try {
			if (connectionProvider.isSimpleJson()) {
				Object[] attributeValue;
				if (propertyValue == null) {
					attributeValue = new Object[0];
				} if (propertyValue instanceof List) {
					attributeValue = ((List<?>) propertyValue).toArray();
				} else if (propertyValue.getClass().isArray()) {
					attributeValue = (Object[]) propertyValue;
				} else {
					attributeValue = new Object[] { propertyValue };
				}

				if (Boolean.TRUE.equals(jsonValue)) {
					StringBuilder jsonString = new StringBuilder("[");
					int count = 0;
					for (Object val : attributeValue) {
						if (count > 0) {
							jsonString.append(", ");
						}
						jsonString.append(String.format("%s", val));
						count++;
					}
					jsonString.append("]");
					return jsonString.toString();
				}
	
				String value = JSON_OBJECT_MAPPER.writeValueAsString((Object[]) attributeValue);
	
				return value;
			} else if (SupportedDbType.POSTGRESQL == connectionProvider.getDbType()) {

				Object[] attributeValue;
				if (propertyValue == null) {
					attributeValue = new Object[0];
				} if (propertyValue instanceof List) {
					attributeValue = ((List<?>) propertyValue).toArray();
				} else if (propertyValue.getClass().isArray()) {
					attributeValue = (Object[]) propertyValue;
				} else {
					attributeValue = new Object[] { propertyValue };
				}

				if (Boolean.TRUE.equals(jsonValue)) {
					StringBuilder jsonString = new StringBuilder("[");
					int count = 0;
					for (Object val : attributeValue) {
						if (count > 0) {
							jsonString.append(", ");
						}
						jsonString.append(String.format("%s", val));
						count++;
					}
					jsonString.append("]");
					return new JsonString(jsonString.toString());
				}
	
				String value = JSON_OBJECT_MAPPER.writeValueAsString((Object[]) attributeValue);
	
				return new JsonString(value);
			} else {
				if (Boolean.TRUE.equals(jsonValue)) {
					String value = String.format("{ \"v\" : %s}", ((Object[]) propertyValue)[0]);
					return value;
				}

				HashMap<String, Object> attributeValue = new HashMap<>();				
				if (propertyValue == null) {
					attributeValue.put("v", null);
				} if (propertyValue instanceof List) {
					attributeValue.put("v", ((List<?>) propertyValue).toArray());
				} else if (propertyValue.getClass().isArray()) {
					attributeValue.put("v", ((Object[]) propertyValue));
				} else if (propertyValue instanceof Map) {
					attributeValue.put("v", new Object[] { propertyValue });
				}

				String value = JSON_OBJECT_MAPPER.writeValueAsString(attributeValue);

				return value;
			}
		} catch (Exception ex) {
			LOG.error("Failed to convert '{}' to json value:", propertyValue, ex);
			throw new MappingException(String.format("Failed to convert '%s' to json value", propertyValue));
		}
	}

	private Object[] convertDbJsonToValue(String jsonValue) {
		try {
			if (connectionProvider.isSimpleJson() || (SupportedDbType.POSTGRESQL == connectionProvider.getDbType())) {
				Object[] values = JSON_OBJECT_MAPPER.readValue(jsonValue, Object[].class);

				if (values != null) {
					for (int i = 0; i < values.length; i++) {
						if (!(values[i] instanceof String)) {
							values[i] = JSON_OBJECT_MAPPER.writeValueAsString(values[i]);
						}
					}
				}

				return values;
			} else {
				HashMap<String, Object> attributeValue = JSON_OBJECT_MAPPER.readValue(jsonValue, HashMap.class);
				
				Object[] values = null;
				if ((attributeValue != null) && attributeValue.containsKey("v")) {
					Object rawValues = attributeValue.get("v");
					if (rawValues instanceof List) {
						return ((List) rawValues).toArray();
					} else {
						values = new Object[] { JSON_OBJECT_MAPPER.writeValueAsString(rawValues) };
					}
				}
	
				return values;
			}
		} catch (Exception ex) {
			LOG.error("Failed to convert json value '{}' to array:", jsonValue, ex);
			throw new MappingException(String.format("Failed to convert json value '%s' to array", jsonValue));
		}
	}

	/*
	 * Prepare single valued attribute value before binding it to DB column
	 */
	private Object convertValueToDbColumn(TableMapping tableMapping, AttributeType attributeType, Object value) {
		if (value instanceof byte[]) {
			if (isBinaryColumn(tableMapping.getTableName(), attributeType.getType())) {
				// Store raw binary value without base64 conversion
				return value;
			}

			// Fallback to base64 encoded string if DB column is not binary
			return Base64.encodeBase64String((byte[]) value);
		}

		return value;
	}

	@Override
	public boolean isBinaryColumn(String tableName, String columnTypeName) {
		if (columnTypeName == null) {
			return false;
		}

		return SqlOperationService.BINARY_TYPE_NAME.equals(columnTypeName)
				|| SqlOperationService.VARBINARY_TYPE_NAME.equals(columnTypeName)
				|| SqlOperationService.TINYBLOB_TYPE_NAME.equals(columnTypeName)
				|| SqlOperationService.BLOB_TYPE_NAME.equals(columnTypeName)
				|| SqlOperationService.MEDIUMBLOB_TYPE_NAME.equals(columnTypeName)
				|| SqlOperationService.LONGBLOB_TYPE_NAME.equals(columnTypeName)
				|| SqlOperationService.BYTEA_TYPE_NAME.equals(columnTypeName);
	}

	public boolean isJsonColumn(String tableName, String columnTypeName) {
		if (columnTypeName == null) {
			return false;
		}

		if ((SupportedDbType.MARIADB == dbType) && SqlOperationService.LONGTEXT_TYPE_NAME.equals(columnTypeName)) {
			return true;
		}
		
//		String engineType = connectionProvider.getEngineType(tableName);
//		if ((engineType != null) && engineType.equalsIgnoreCase("mariadb")) {
//			return "longtext".equals(columnTypeName);
//		}

		return SqlOperationService.JSON_TYPE_NAME.equals(columnTypeName) || SqlOperationService.JSONB_TYPE_NAME.equals(columnTypeName);
		
	}

	private AttributeType getAttributeType(Map<String, AttributeType> columTypes, AttributeData attribute) {
		return columTypes.get(attribute.getName().toLowerCase());
	}

	@Override
	public PersistenceMetadata getPersistenceMetadata(String primaryKey) {
		try {
			DatabaseMetaData databaseMetaData = getMetadata();

			String databaseName = null;
			try (Connection con = connectionProvider.getConnection()) {
				databaseName = con.getCatalog();
			}
			
			String schemaName  = connectionProvider.getSchemaName();
			String productName = databaseMetaData.getDatabaseProductName();
			String productVersion = databaseMetaData.getDatabaseProductVersion();
			
			String driverName  = databaseMetaData.getDriverName();
			String driverVersion  = databaseMetaData.getDriverVersion();


			PersistenceMetadata metadata = new PersistenceMetadata(databaseName, schemaName, productName, productVersion, driverName, driverVersion);

			return metadata;
		} catch (SQLException ex) {
			LOG.error("Failed to collect database metadata", ex);
		}

		return null;
	}

	@Override
	public Map<String, Map<String, AttributeType>> getTableColumnsMap() {
		return connectionProvider.getTableColumnsMap();
	}

	private boolean isPreHashedPassword(String password) {
		if (persistenceExtension != null) {
			// Extension may use its own hash format
			return PasswordEncryptionHelper.findAlgorithmString(password) != null;
		}

		// Unknown {prefix} would be stored and later compared as plaintext
		return PasswordEncryptionHelper.findAlgorithm(password) != null;
	}

	private static List<String> getAttributeNames(Collection<AttributeData> attributes) {
		List<String> names = new ArrayList<String>();
		if (attributes != null) {
			for (AttributeData attribute : attributes) {
				names.add(attribute.getName());
			}
		}
		return names;
	}

	private static List<String> describeModifications(List<AttributeDataModification> mods) {
		List<String> descriptions = new ArrayList<String>();
		if (mods != null) {
			for (AttributeDataModification mod : mods) {
				AttributeData attribute = mod.getAttribute() != null ? mod.getAttribute() : mod.getOldAttribute();
				descriptions.add(mod.getModificationType() + ":" + (attribute == null ? null : attribute.getName()));
			}
		}
		return descriptions;
	}

}
