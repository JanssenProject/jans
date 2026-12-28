/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import java.io.File;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Properties;

import org.apache.commons.dbcp2.ConnectionFactory;
import org.apache.commons.dbcp2.DriverManagerConnectionFactory;
import org.apache.commons.dbcp2.PoolableConnection;
import org.apache.commons.dbcp2.PoolableConnectionFactory;
import org.apache.commons.dbcp2.PoolingDataSource;
import org.apache.commons.pool2.ObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.querydsl.sql.Configuration;
import com.querydsl.sql.SQLQueryFactory;
import com.querydsl.sql.SQLTemplates;
import com.querydsl.sql.SQLTemplatesRegistry;

import io.jans.orm.exception.KeyConversionException;
import io.jans.orm.exception.operation.ConfigurationException;
import io.jans.orm.exception.operation.ConnectionException;
import io.jans.orm.model.AttributeType;
import io.jans.orm.operation.auth.PasswordEncryptionHelper;
import io.jans.orm.operation.auth.PasswordEncryptionMethod;
import io.jans.orm.sql.dsl.template.MariaDBJsonTemplates;
import io.jans.orm.sql.dsl.template.MySQLJsonTemplates;
import io.jans.orm.sql.dsl.template.PostgreSQLJsonTemplates;
import io.jans.orm.sql.model.ResultCode;
import io.jans.orm.sql.model.TableMapping;
import io.jans.orm.sql.operation.SqlOperationService;
import io.jans.orm.sql.operation.SupportedDbType;
import io.jans.orm.util.ArrayHelper;
import io.jans.orm.util.PropertiesHelper;
import io.jans.orm.util.SensitiveDataMasker;
import io.jans.orm.util.StringHelper;

/**
 * Perform connection pool initialization
 *
 * @author Yuriy Movchan Date: 12/18/2020
 */
public class SqlConnectionProvider {

	private static final Logger LOG = LoggerFactory.getLogger(SqlConnectionProvider.class);

	public static String DB_PROPERTY_MYSQL_SIMPLE_JSON = "mysql.simple-json";

	private static final String MYSQL_QUERY_ENGINE_TYPE = "SELECT TABLE_NAME, ENGINE FROM information_schema.tables WHERE table_schema = ?";

	private static final String MYSQL_QUERY_CONSTRAINT_CHECK = "SELECT CONSTRAINT_SCHEMA AS TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, CHECK_CLAUSE AS DEFINITION FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = ? ORDER BY TABLE_SCHEMA, TABLE_NAME";

	private static final String VALIDATION_QUERY = "SELECT 1";
	private static final int VALIDATION_QUERY_TIMEOUT_SECONDS = 5;

	private static final String DRIVER_PROPERTIES_PREFIX = "connection.driver-property";
	private static final String PASSWORD_METHOD_PREFIX = "password.method";

	// Only these properties are logged on failure; connection.uri and driver properties may embed credentials
	static final String[] LOGGABLE_PROPERTIES = { "db.schema.name", "jdbc.driver.class-name", "auth.userName",
			"db.disable.time-zone", "password.encryption.method", "orm.validate-after-update",
			"connection.pool.create-max-wait-time-millis", "connection.pool.max-idle", "connection.pool.max-total",
			"connection.pool.max-wait-time-millis", "connection.pool.min-evictable-idle-time-millis",
			"connection.pool.min-idle", "connection.pool.test-on-borrow", "connection.pool.test-on-create",
			"connection.pool.test-on-return", "connection.pool.test-while-idle",
			"connection.pool.time-between-eviction-runs-millis", "connection.pool.validation-enabled",
			"connection.pool.circuit-breaker-enabled" };

	private Properties props;

	private String connectionUri;
	private Properties connectionProperties;

	private GenericObjectPoolConfig<PoolableConnection> objectPoolConfig;
	private PoolingDataSource<PoolableConnection> poolingDataSource;

	private int creationResultCode;

	private ArrayList<String> binaryAttributes, certificateAttributes;

	private PasswordEncryptionMethod passwordEncryptionMethod;

	private SupportedDbType dbType;
	private String dbVersion;

	private String schemaName;

	private SQLTemplates sqlTemplates;

	private SQLQueryFactory sqlQueryFactory;

	private Map<String, Map<String, AttributeType>> tableColumnsMap;
	private Map<String, String> tableEnginesMap = new HashMap<>();
	private Map<String, ArrayList<String>> tableJsonColumnsMap = new HashMap<>();
	
	private boolean disableTimeZone = false;

	private boolean simpleJson = false;

	private boolean validateAfterUpdate;

	private boolean connectionPoolValidationEnabled;

	private boolean circuitBreakerEnabled = true;

	protected SqlConnectionProvider() {
	}

	public SqlConnectionProvider(Properties props) {
		this.props = props;
		this.tableColumnsMap = new HashMap<>();
	}

	public void create() {
		try {
			init();
			initDsl();
		} catch (Exception ex) {
			this.creationResultCode = ResultCode.OPERATIONS_ERROR_INT_VALUE;

			LOG.error("Failed to create connection pool with properties: '{}'. Exception: {}",
					SensitiveDataMasker.allowlistProperties(props, LOGGABLE_PROPERTIES), ex.getClass().getName());
		}
	}

	protected void init() throws Exception {
		if (!props.containsKey("db.schema.name")) {
			throw new ConfigurationException("Property 'db.schema.name' is mandatory!");
		}
		this.schemaName = props.getProperty("db.schema.name");

		if (!props.containsKey("connection.uri")) {
			throw new ConfigurationException("Property 'connection.uri' is mandatory!");
		}
		this.connectionUri = props.getProperty("connection.uri");

		Properties filteredDriverProperties = PropertiesHelper.findProperties(props, DRIVER_PROPERTIES_PREFIX, ".");
		this.connectionProperties = new Properties();
		for (Entry<Object, Object> driverPropertyEntry : filteredDriverProperties.entrySet()) {
			String key = StringHelper.toString(driverPropertyEntry.getKey())
					.substring(DRIVER_PROPERTIES_PREFIX.length() + 1);
			String value = StringHelper.toString(driverPropertyEntry.getValue());

			connectionProperties.put(key, value);
		}

		String userName = props.getProperty("auth.userName");
		String userPassword = props.getProperty("auth.userPassword");

		connectionProperties.setProperty("user", userName);
		connectionProperties.setProperty("password", userPassword);

		// PostgreSQL
		resolveTrustStorePropertyPath("sslfactoryarg");

		// MySQL
		resolveTrustStorePropertyPath("trustCertificateKeyStoreUrl");

		if (props.containsKey("db.disable.time-zone")) {
			disableTimeZone = StringHelper.toBoolean(props.getProperty("db.disable.time-zone"), false);
		}

		this.objectPoolConfig = new GenericObjectPoolConfig<>();

		Integer cpMaxTotal = StringHelper.toInteger(props.getProperty("connection.pool.max-total"), null);
		if (cpMaxTotal != null) {
			objectPoolConfig.setMaxTotal(cpMaxTotal);
		}

		Integer cpMaxIdle = StringHelper.toInteger(props.getProperty("connection.pool.max-idle"), null);
		if (cpMaxIdle != null) {
			objectPoolConfig.setMaxIdle(cpMaxIdle);
		}

		Integer cpMinIdle = StringHelper.toInteger(props.getProperty("connection.pool.min-idle"), null);
		if (cpMinIdle != null) {
			objectPoolConfig.setMinIdle(cpMinIdle);
		}

		Integer cpMaxWaitTimeMillis = StringHelper.toInteger(props.getProperty("connection.pool.max-wait-time-millis"),
				null);
		if (cpMaxWaitTimeMillis != null) {
			objectPoolConfig.setMaxWaitMillis(cpMaxWaitTimeMillis);
		}

		Integer cpMinEvictableIdleTimeMillis = StringHelper
				.toInteger(props.getProperty("connection.pool.min-evictable-idle-time-millis"), null);
        if (cpMinEvictableIdleTimeMillis != null) {
			objectPoolConfig.setMinEvictableIdleTimeMillis(cpMinEvictableIdleTimeMillis);
		}

		Boolean testOnCreate = StringHelper.toBoolean(props.getProperty("connection.pool.test-on-create"), null);
		if (testOnCreate != null) {
			objectPoolConfig.setTestOnCreate(testOnCreate);
		}

		Boolean testOnReturn = StringHelper.toBoolean(props.getProperty("connection.pool.test-on-return"), null);
		if (testOnReturn != null) {
			objectPoolConfig.setTestOnReturn(testOnReturn);
		}
		Boolean connectionPoolValidationEnabled = StringHelper.toBoolean(props.getProperty("connection.pool.validation-enabled"), null);
		this.connectionPoolValidationEnabled = (connectionPoolValidationEnabled == null) || connectionPoolValidationEnabled.booleanValue();
        LOG.debug("Connection pool validation enabled: '{}'", this.connectionPoolValidationEnabled);

		this.circuitBreakerEnabled = parseCircuitBreakerEnabled(props.getProperty("connection.pool.circuit-breaker-enabled"), LOG);
		if (!this.circuitBreakerEnabled) {
			LOG.info("Connection pool circuit breaker is disabled");
		}

		Boolean testOnBorrow = StringHelper.toBoolean(props.getProperty("connection.pool.test-on-borrow"), null);
		if (testOnBorrow != null) {
			objectPoolConfig.setTestOnBorrow(testOnBorrow);
		} else {
			objectPoolConfig.setTestOnBorrow(this.connectionPoolValidationEnabled);
		}

		Boolean testWhileIdle = StringHelper.toBoolean(props.getProperty("connection.pool.test-while-idle"), null);
		if (testWhileIdle != null) {
			objectPoolConfig.setTestWhileIdle(testWhileIdle);
		}

		Long timeBetweenEvictionRunsMillis = StringHelper.toLong(props.getProperty("connection.pool.time-between-eviction-runs-millis"), null);
		if (timeBetweenEvictionRunsMillis != null) {
			objectPoolConfig.setTimeBetweenEvictionRunsMillis(timeBetweenEvictionRunsMillis);
		}

		Boolean validateAfterUpdate = StringHelper.toBoolean(props.getProperty("orm.validate-after-update"), null);
		if (validateAfterUpdate != null) {
			this.validateAfterUpdate = validateAfterUpdate.booleanValue();
	        LOG.debug("ORM validate after update: '{}'", this.validateAfterUpdate);
		}

		// Read properties which override default hash method parameters
		Properties filteredPasswordMethodProperties = PropertiesHelper.findProperties(props, PASSWORD_METHOD_PREFIX, ".");
		HashMap<String, String> passwordMethodProperties = new HashMap<>();
		for (Entry<Object, Object> passwordMethodEntry : filteredPasswordMethodProperties.entrySet()) {
			String key = StringHelper.toString(passwordMethodEntry.getKey()).substring(PASSWORD_METHOD_PREFIX.length() + 1);
			String value = StringHelper.toString(passwordMethodEntry.getValue());
			
			passwordMethodProperties.put(key, value);
		}
		PasswordEncryptionHelper.configureParameters(passwordMethodProperties);

		openWithWaitImpl();
		LOG.info("Created connection pool");

		if (props.containsKey("password.encryption.method")) {
			this.passwordEncryptionMethod = PasswordEncryptionMethod
					.getMethod(props.getProperty("password.encryption.method"));
		} else {
			this.passwordEncryptionMethod = PasswordEncryptionMethod.HASH_METHOD_SSHA256;
		}

		this.binaryAttributes = new ArrayList<String>();
		if (props.containsKey("binaryAttributes")) {
			String[] binaryAttrs = StringHelper.split(props.get("binaryAttributes").toString().toLowerCase(), ",");
			this.binaryAttributes.addAll(Arrays.asList(binaryAttrs));
		}
		LOG.debug("Using next binary attributes: '{}'", binaryAttributes);

		this.certificateAttributes = new ArrayList<String>();
		if (props.containsKey("certificateAttributes")) {
			String[] binaryAttrs = StringHelper.split(props.get("certificateAttributes").toString().toLowerCase(), ",");
			this.certificateAttributes.addAll(Arrays.asList(binaryAttrs));
		}
		LOG.debug("Using next binary certificateAttributes: '{}'", certificateAttributes);

		try (Connection con = this.poolingDataSource.getConnection()) {
			DatabaseMetaData databaseMetaData = con.getMetaData();
			String dbTypeString = databaseMetaData.getDatabaseProductName();
			this.dbType = SupportedDbType.resolveDbType(dbTypeString.toLowerCase());

			if (this.dbType == null) {
				throw new ConnectionException(String.format("Database type '%s' is not supported", dbTypeString));
			}

			this.dbVersion = databaseMetaData.getDatabaseProductVersion().toLowerCase();
			if ((this.dbVersion != null) && this.dbVersion.toLowerCase().contains("mariadb")) {
				this.dbType = SupportedDbType.MARIADB;
			}
			LOG.debug("Database product name: '{}'", dbType);

			if (SupportedDbType.MYSQL == dbType) {
				simpleJson = StringHelper.toBoolean(props.getProperty(DB_PROPERTY_MYSQL_SIMPLE_JSON), false);
			}
			if (simpleJson) {
				LOG.debug("Using simple JSON fromat");
			}

			loadTableMetaData(databaseMetaData, con);
		} catch (Exception ex) {
			throw new ConnectionException("Failed to detect database product name and load metadata", ex);
		}

		this.creationResultCode = ResultCode.SUCCESS_INT_VALUE;
	}

	private void resolveTrustStorePropertyPath(String filePropertyName) {
		String sslFactoryArg = connectionProperties.getProperty(filePropertyName);
		if (StringHelper.isEmpty(sslFactoryArg) || !sslFactoryArg.startsWith("file:")) {
			return;
		}

		String path = sslFactoryArg.substring("file:".length());
		if (new File(path).isAbsolute()) {
			return;
		}

		String jansBase = System.getProperty("jans.base");
		if (StringHelper.isEmpty(jansBase)) {
			return;
		}

		File resolvedFile = new File(jansBase + File.separator + "conf" + File.separator + path);
		connectionProperties.setProperty(filePropertyName, "file:" + resolvedFile.getAbsolutePath());
	}

	private void loadTableMetaData(DatabaseMetaData databaseMetaData, Connection con) throws SQLException {
		long takes = System.currentTimeMillis();

		if (SupportedDbType.MYSQL == dbType) {
			LOG.info("Detecting engine types...");
			PreparedStatement preparedStatement = con.prepareStatement(MYSQL_QUERY_ENGINE_TYPE);
			preparedStatement.setString(1, schemaName);

			try (ResultSet tableEnginesResultSet = preparedStatement.executeQuery()) {
				while (tableEnginesResultSet.next()) {
					String tableName = tableEnginesResultSet.getString("TABLE_NAME");
					String engineName = tableEnginesResultSet.getString("ENGINE");

					tableEnginesMap.put(tableName, engineName);
				}
			}
		}

		if (SupportedDbType.MARIADB == dbType) {
			LOG.info("Loading contrains to identify JSON columns ...");
			PreparedStatement preparedStatement = con.prepareStatement(MYSQL_QUERY_CONSTRAINT_CHECK);
			preparedStatement.setString(1, schemaName);

			try (ResultSet tableEnginesResultSet = preparedStatement.executeQuery()) {
				while (tableEnginesResultSet.next()) {
					String tableName = tableEnginesResultSet.getString("TABLE_NAME");
					String constraintName = tableEnginesResultSet.getString("CONSTRAINT_NAME");
					String definition = tableEnginesResultSet.getString("DEFINITION");

					ArrayList<String> tableJsonColumns = tableJsonColumnsMap.get(tableName);
					if (tableJsonColumns == null) {
						tableJsonColumns = new ArrayList<>();
						tableJsonColumnsMap.put(tableName, tableJsonColumns);
					}

					if ((definition != null) && definition.toLowerCase().contains("json_valid")) { // Example:
																									// json_valid(`memberOf`)
						tableJsonColumns.add(constraintName.toLowerCase());
					}
				}
			}
			LOG.debug("Found JSON constrains: '{}'.", tableJsonColumnsMap);
		}

		LOG.info("Scanning DB metadata...");
		try (ResultSet tableResultSet = databaseMetaData.getTables(null, schemaName, null, new String[] { "TABLE" })) {
			while (tableResultSet.next()) {
				String tableName = tableResultSet.getString("TABLE_NAME");
				Map<String, AttributeType> tableColumns = new HashMap<>();

				// String engineType = tableEnginesMap.get(tableName);

				LOG.debug("Found table: '{}'.", tableName);
				try (ResultSet columnResultSet = databaseMetaData.getColumns(null, schemaName, tableName, null)) {
					while (columnResultSet.next()) {
						String defColumnName = columnResultSet.getString("COLUMN_NAME");
						String columnName = defColumnName.toLowerCase();
						String columnTypeName = columnResultSet.getString("TYPE_NAME").toLowerCase();

						if ((SupportedDbType.MARIADB == dbType) && SqlOperationService.LONGTEXT_TYPE_NAME.equalsIgnoreCase(columnTypeName)) {
							ArrayList<String> tableJsonColumns = tableJsonColumnsMap.get(tableName);
							if ((tableJsonColumns != null) && tableJsonColumns.contains(columnName)) {
								columnTypeName = SqlOperationService.JSON_TYPE_NAME;
							}
						}

						if (SqlOperationService.JSONB_TYPE_NAME.equalsIgnoreCase(columnTypeName)) {
							columnTypeName = SqlOperationService.JSONB_TYPE_NAME;
						}

						boolean multiValued = SqlOperationService.JSON_TYPE_NAME.equals(columnTypeName)
								|| SqlOperationService.JSONB_TYPE_NAME.equals(columnTypeName);

						AttributeType attributeType = new AttributeType(defColumnName, columnName, columnTypeName, multiValued);
						tableColumns.put(columnName, attributeType);
					}
				}

				tableColumnsMap.put(StringHelper.toLowerCase(tableName), Collections.unmodifiableMap(tableColumns));
			}
		}

		takes = System.currentTimeMillis() - takes;
		LOG.info("Metadata scan finisehd in {} milliseconds", takes);
	}

	private void initDsl() throws SQLException {
		SQLTemplatesRegistry templatesRegistry = new SQLTemplatesRegistry();
		try (Connection con = poolingDataSource.getConnection()) {
			DatabaseMetaData databaseMetaData = con.getMetaData();
			SQLTemplates.Builder sqlBuilder = templatesRegistry.getBuilder(databaseMetaData);
			if (SupportedDbType.MYSQL == dbType) {
				sqlBuilder = MySQLJsonTemplates.builder();
			} else if (SupportedDbType.MARIADB == dbType) {
				sqlBuilder = MariaDBJsonTemplates.builder();
			} else if (SupportedDbType.POSTGRESQL == dbType) {
				sqlBuilder = PostgreSQLJsonTemplates.builder().quote();
			}
			this.sqlTemplates = sqlBuilder.printSchema().build();
			Configuration configuration = new Configuration(sqlTemplates);

			this.sqlQueryFactory = new SQLQueryFactory(configuration, poolingDataSource);
		}
	}

	private void openWithWaitImpl() throws Exception {
		long connectionMaxWaitTimeMillis = StringHelper
				.toLong(props.getProperty("connection.pool.create-max-wait-time-millis"), 30 * 1000L);
		LOG.debug("Using connection timeout: '{}'", connectionMaxWaitTimeMillis);

		Exception lastException = null;

		int attempt = 0;
		long currentTime = System.currentTimeMillis();
		long maxWaitTime = currentTime + connectionMaxWaitTimeMillis;
		do {
			attempt++;
			if (attempt > 0) {
				LOG.info("Attempting to create connection pool: '{}'", attempt);
			}

			try {
				open();
				if (isConnected()) {
					break;
				} else {
					LOG.info("Failed to connect to DB");
					destroy();
					throw new ConnectionException("Failed to create connection pool");
				}
			} catch (Exception ex) {
				lastException = ex;
			}

			try {
				Thread.sleep(5000);
			} catch (InterruptedException ex) {
				LOG.error("Exception happened in sleep", ex);
				return;
			}
			currentTime = System.currentTimeMillis();
		} while (maxWaitTime > currentTime);

		if (lastException != null) {
			throw lastException;
		}
	}

	// Unlike the neighbouring boolean keys, an unrecognised value must not turn this protection off
	static boolean parseCircuitBreakerEnabled(String rawValue, Logger log) {
		if (rawValue == null || rawValue.trim().isEmpty()) {
			return true;
		}

		String value = rawValue.trim();
		if ("true".equalsIgnoreCase(value)) {
			return true;
		}
		if ("false".equalsIgnoreCase(value)) {
			return false;
		}

		log.warn("Ignoring value '{}' of connection.pool.circuit-breaker-enabled: expected true or false; the circuit breaker stays enabled", rawValue);
		return true;
	}

	private ConnectionFactory createConnectionFactory(ConnectionFactory driverConnectionFactory) {
		if (!circuitBreakerEnabled) {
			return driverConnectionFactory;
		}

		boolean poolValidatesNewConnections = objectPoolConfig.getTestOnBorrow() || objectPoolConfig.getTestOnCreate();
		if (!poolValidatesNewConnections) {
			return new CircuitBreakerConnectionFactory(driverConnectionFactory);
		}

		// The pool validates a new connection only after the factory returned it (on borrow or on create), so the
		// breaker validates it the same way to count a login accepted by a proxy, with the database down, as a
		// failed attempt.
		return new CircuitBreakerConnectionFactory(driverConnectionFactory,
				connectionPoolValidationEnabled ? VALIDATION_QUERY : null, VALIDATION_QUERY_TIMEOUT_SECONDS);
	}

	private void open() {
		DriverManagerConnectionFactory driverConnectionFactory = new DriverManagerConnectionFactory(connectionUri, connectionProperties);
		ConnectionFactory connectionFactory = createConnectionFactory(driverConnectionFactory);
		PoolableConnectionFactory poolableConnectionFactory = new PoolableConnectionFactory(connectionFactory, null);
		if (connectionPoolValidationEnabled) {
			poolableConnectionFactory.setValidationQuery(VALIDATION_QUERY);
			poolableConnectionFactory.setValidationQueryTimeout(Duration.ofSeconds(VALIDATION_QUERY_TIMEOUT_SECONDS));
		}
		ObjectPool<PoolableConnection> objectPool = new GenericObjectPool<>(poolableConnectionFactory,
				objectPoolConfig);

		this.poolingDataSource = new PoolingDataSource<>(objectPool);
		poolableConnectionFactory.setPool(objectPool);
	}

	public boolean destroy() {
		boolean result = true;
		if (this.poolingDataSource != null) {
			try {
				this.poolingDataSource.close();
			} catch (RuntimeException ex) {
				LOG.error("Failed to close connection pool", ex);
				result = false;
			} catch (SQLException ex) {
				LOG.error("Failed to close connection pool. Erorr code: '{}'", ex.getErrorCode(), ex);
				result = false;
			}
		}

		return result;
	}

	public boolean isConnected() {
		if (this.poolingDataSource == null) {
			return false;
		}

		boolean isConnected = true;
		try (Connection con = this.poolingDataSource.getConnection()) {
			return con.isValid(30);
		} catch (Exception ex) {
			// Driver messages may echo connection.uri, which can embed credentials
			LOG.error("Failed to check connection. Exception: {}", ex.getClass().getName());
			isConnected = false;
		}

		return isConnected;
	}

	public int getCreationResultCode() {
		return creationResultCode;
	}

	public boolean isCreated() {
		return ResultCode.SUCCESS_INT_VALUE == creationResultCode;
	}

	public ArrayList<String> getBinaryAttributes() {
		return binaryAttributes;
	}

	public ArrayList<String> getCertificateAttributes() {
		return certificateAttributes;
	}

	public boolean isBinaryAttribute(String attributeName) {
		if (StringHelper.isEmpty(attributeName)) {
			return false;
		}

		return binaryAttributes.contains(attributeName.toLowerCase());
	}

	public boolean isCertificateAttribute(String attributeName) {
		if (StringHelper.isEmpty(attributeName)) {
			return false;
		}

		return certificateAttributes.contains(attributeName.toLowerCase());
	}

	public PasswordEncryptionMethod getPasswordEncryptionMethod() {
		return passwordEncryptionMethod;
	}

	public String getSchemaName() {
		return schemaName;
	}

	public SQLQueryFactory getSqlQueryFactory() {
		return sqlQueryFactory;
	}

	public SQLTemplates getSqlTemplates() {
		return sqlTemplates;
	}

	public TableMapping getTableMappingByKey(String key, String objectClass) {
		String tableName = objectClass;
		Map<String, AttributeType> columTypes = tableColumnsMap.get(StringHelper.toLowerCase(tableName));
		if ("_".equals(key)) {
			return new TableMapping("", tableName, objectClass, columTypes);
		}

		String[] baseNameParts = key.split("_");
		if (ArrayHelper.isEmpty(baseNameParts)) {
			throw new KeyConversionException("Failed to determine base key part!");
		}

		TableMapping tableMapping = new TableMapping(baseNameParts[0], tableName, objectClass, columTypes);

		return tableMapping;
	}

	public String getEngineType(String objectClass) {
		String tableName = objectClass;

		return tableEnginesMap.get(tableName);
	}

	public Connection getConnection() {
		try {
			return this.poolingDataSource.getConnection();
		} catch (SQLException ex) {
			throw new ConnectionException("Failed to get connection from pool", ex);
		}
	}

	public DatabaseMetaData getDatabaseMetaData() {
		try (Connection con = this.poolingDataSource.getConnection()) {
			DatabaseMetaData databaseMetaData = con.getMetaData();
			return databaseMetaData;
		} catch (SQLException ex) {
			throw new ConnectionException("Failed to get database metadata", ex);
		}
	}

	public Map<String, Map<String, AttributeType>> getTableColumnsMap() {
		return tableColumnsMap;
	}

	public SupportedDbType getDbType() {
		return dbType;
	}

	public boolean isDisableTimeZone() {
		return disableTimeZone;
	}

	public boolean isSimpleJson() {
		return simpleJson;
	}

	public boolean isValidateAfterUpdate() {
		return validateAfterUpdate;
	}

}
