/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.testng.SkipException;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.querydsl.sql.SQLBaseListener;
import com.querydsl.sql.SQLBindings;
import com.querydsl.sql.SQLListenerContext;

import io.jans.orm.model.base.CustomObjectAttribute;
import io.jans.orm.search.filter.Filter;
import io.jans.orm.sql.impl.SqlEntryManager;
import io.jans.orm.test.model.SimpleSession;
import io.jans.orm.test.model.SimpleUser;

/**
 * Checks that an equality filter on a multi-valued (JSON) column, as the ORM generates it, can use the
 * index which jans-linux-setup creates for this column: <code>jansPerson.jansExtUid</code> and
 * <code>jansSessId.deviceSecret</code>.
 *
 * The test takes the statement which the ORM really executes and runs EXPLAIN on it.
 * <ul>
 * <li>MySQL: the setup index (a multi-valued index on the path '$') must be in <code>possible_keys</code>.
 * The optimizer lists an expression index there only when the expression of the query is the same as the
 * expression of the index. <code>key</code> is not checked, because on a small table the optimizer can
 * prefer a table scan.</li>
 * <li>PostgreSQL: the setup index (GIN on the column) must be in the plan. The session sets
 * <code>enable_seqscan = off</code>, because on a small table the planner prefers a sequential scan even
 * when the index can be used.</li>
 * </ul>
 * Run it against a database that was installed with the current mysql_index.json or pgsql_index.json.
 */
public class SqlMultiValuedIndexUsageTest extends BaseOrmTest {

	private static final String PEOPLE_BASE_DN = "ou=people,o=jans";
	private static final String SESSIONS_BASE_DN = "ou=sessions,o=jans";

	private SqlEntryManager sqlEntryManager;
	private boolean mysql;
	private String schema;
	private final CapturingListener listener = new CapturingListener();

	private SimpleUser persistedUser;
	private SimpleSession persistedSession;
	private String extUid1;
	private String extUid2;
	private String deviceSecret1;
	private String deviceSecret2;

	@BeforeClass
	public void checkEnvironment() throws Exception {
		requirePersistenceType(SQL);

		if (!(entryManager instanceof SqlEntryManager)) {
			throw new SkipException("Test requires SqlEntryManager");
		}
		sqlEntryManager = (SqlEntryManager) entryManager;

		String product = sqlEntryManager.getOperationService().getMetadata().getDatabaseProductName().toLowerCase();
		if (product.contains("mysql")) {
			mysql = true;
		} else if (!product.contains("postgres")) {
			throw new SkipException(String.format("Test checks MySQL and PostgreSQL indexes but database is '%s'", product));
		}

		schema = sqlEntryManager.getOperationService().getConnectionProvider().getSchemaName();
		sqlEntryManager.getOperationService().getConnectionProvider().getSqlQueryFactory().getConfiguration()
				.addListener(listener);
	}

	@AfterClass(alwaysRun = true)
	public void cleanup() {
		listener.stop();
		if (entryManager == null) {
			return;
		}

		if (persistedUser != null) {
			try {
				entryManager.remove(persistedUser.getDn(), SimpleUser.class);
			} catch (Exception ex) {
				// Test cleanup should not fail test run
			}
		}
		if (persistedSession != null) {
			try {
				entryManager.remove(persistedSession.getDn(), SimpleSession.class);
			} catch (Exception ex) {
				// Test cleanup should not fail test run
			}
		}
	}

	@Test
	public void createEntries() {
		String inum = getRandomInum();
		extUid1 = "idx-test:" + inum + ":a";
		extUid2 = "idx-test:" + inum + ":b";

		SimpleUser user = new SimpleUser();
		user.setDn(String.format("inum=%s,%s", inum, PEOPLE_BASE_DN));
		user.setUserId("idx_user_" + inum);
		user.getCustomAttributes().add(new CustomObjectAttribute("jansExtUid", Arrays.asList(extUid1, extUid2)).multiValued());
		entryManager.persist(user);
		persistedUser = user;

		deviceSecret1 = UUID.randomUUID().toString();
		deviceSecret2 = UUID.randomUUID().toString();

		SimpleSession session = new SimpleSession();
		session.setId(UUID.randomUUID().toString());
		session.setDn(String.format("jansId=%s,%s", session.getId(), SESSIONS_BASE_DN));
		session.setDeviceSecrets(new ArrayList<>(Arrays.asList(deviceSecret1, deviceSecret2)));
		entryManager.persist(session);
		persistedSession = session;
	}

	@Test(dependsOnMethods = "createEntries")
	public void setupCreatesIndexOnPersonExtUid() throws Exception {
		assertTrue(!findSetupIndexNames("jansPerson", "jansExtUid").isEmpty(),
				"No usable multi-valued index on jansPerson.jansExtUid. Is the database installed with the current index file?");
	}

	@Test(dependsOnMethods = "createEntries")
	public void setupCreatesIndexOnSessionDeviceSecret() throws Exception {
		assertTrue(!findSetupIndexNames("jansSessId", "deviceSecret").isEmpty(),
				"No usable multi-valued index on jansSessId.deviceSecret. Is the database installed with the current index file?");
	}

	@Test(dependsOnMethods = "setupCreatesIndexOnPersonExtUid")
	public void extUidEqualityFilterUsesIndex() throws Exception {
		// jansExtUid is a custom attribute of the entry, so the filter has to tell the ORM that it is multi-valued
		Filter filter = Filter.createEqualityFilter("jansExtUid", extUid2).multiValued();

		listener.start("jansExtUid");
		List<SimpleUser> found = entryManager.findEntries(PEOPLE_BASE_DN, SimpleUser.class, filter);
		SQLBindings bindings = listener.stop();

		assertEquals(found.size(), 1);
		assertEquals(found.get(0).getDn(), persistedUser.getDn());
		assertIndexUsed(bindings, "jansPerson", "jansExtUid");
	}

	@Test(dependsOnMethods = "setupCreatesIndexOnSessionDeviceSecret")
	public void deviceSecretEqualityFilterUsesIndex() throws Exception {
		Filter filter = Filter.createEqualityFilter("deviceSecret", deviceSecret2);

		listener.start("deviceSecret");
		List<SimpleSession> found = entryManager.findEntries(SESSIONS_BASE_DN, SimpleSession.class, filter);
		SQLBindings bindings = listener.stop();

		assertEquals(found.size(), 1);
		assertEquals(found.get(0).getDn(), persistedSession.getDn());
		assertIndexUsed(bindings, "jansSessId", "deviceSecret");
	}

	@Test(dependsOnMethods = { "extUidEqualityFilterUsesIndex", "deviceSecretEqualityFilterUsesIndex" })
	public void unknownValuesAreNotFound() {
		assertTrue(entryManager.findEntries(PEOPLE_BASE_DN, SimpleUser.class,
				Filter.createEqualityFilter("jansExtUid", extUid1 + ":missing").multiValued()).isEmpty());
		assertTrue(entryManager.findEntries(SESSIONS_BASE_DN, SimpleSession.class,
				Filter.createEqualityFilter("deviceSecret", UUID.randomUUID().toString())).isEmpty());
	}

	/*
	 * Control: a lookup whose expression differs from the index expression cannot use the setup index. It
	 * shows that the check above sees the difference between a matching and a non-matching expression.
	 * MySQL: ->> returns an unquoted string. PostgreSQL: jsonb_path_query_array(col, '$[*]') is not the column.
	 */
	@Test(dependsOnMethods = "setupCreatesIndexOnSessionDeviceSecret")
	public void nonMatchingExpressionDoesNotUseIndex() throws Exception {
		List<String> indexNames = findSetupIndexNames("jansSessId", "deviceSecret");
		String value = String.format("[\"%s\"]", deviceSecret1);

		if (mysql) {
			String sql = String.format("SELECT 1 FROM `%s`.`jansSessId` WHERE JSON_CONTAINS(`deviceSecret`->>'$', CAST(? AS JSON))", schema);
			String plan = explain(sql, Arrays.asList(value));
			for (String indexName : indexNames) {
				assertFalse(plan.contains(indexName), "The ->> form uses the index " + indexName + ": " + plan);
			}
		} else {
			String sql = String.format("SELECT 1 FROM \"%s\".\"jansSessId\" WHERE jsonb_path_query_array(\"deviceSecret\", '$[*]') @> ?::jsonb", schema);
			String plan = explain(sql, Arrays.asList(value));
			for (String indexName : indexNames) {
				assertFalse(plan.contains("\"" + indexName + "\""), "The expression form uses the index " + indexName + ": " + plan);
			}
		}
	}

	private void assertIndexUsed(SQLBindings bindings, String table, String column) throws Exception {
		assertNotNull(bindings, "The ORM did not execute a filter statement for " + column);

		List<String> indexNames = findSetupIndexNames(table, column);
		String plan = explain(bindings.getSQL(), bindings.getNullFriendlyBindings());

		boolean used = false;
		for (String indexName : indexNames) {
			// MySQL lists candidates in possible_keys, PostgreSQL names the chosen index in the plan
			used |= plan.contains(mysql ? indexName : "\"" + indexName + "\"");
		}
		assertTrue(used, String.format("The optimizer does not use the index of %s.%s for the statement '%s'. Indexes: %s, plan: %s",
				table, column, bindings.getSQL(), indexNames, plan));
	}

	/*
	 * Names of the setup indexes of the column which match the ORM equality filter.
	 * MySQL: a multi-valued index cast(json_extract(`column`,'$') as char(N) array).
	 * PostgreSQL: a GIN index on the column itself, the same as the operand of the ORM filter column @> '[...]'::jsonb.
	 */
	private List<String> findSetupIndexNames(String table, String column) throws Exception {
		List<String> names = new ArrayList<>();

		String sql = mysql
				? "SELECT DISTINCT index_name AS name, expression AS definition FROM information_schema.statistics "
						+ "WHERE table_schema = ? AND table_name = ? AND expression IS NOT NULL"
				: "SELECT indexname AS name, indexdef AS definition FROM pg_indexes WHERE schemaname = ? AND tablename = ?";

		try (Connection connection = sqlEntryManager.getOperationService().getConnection();
				PreparedStatement statement = connection.prepareStatement(sql)) {
			statement.setString(1, schema);
			statement.setString(2, table);
			try (ResultSet resultSet = statement.executeQuery()) {
				while (resultSet.next()) {
					String definition = resultSet.getString("definition").toLowerCase().replace("\\", "");
					boolean matches;
					if (mysql) {
						matches = definition.contains("json_extract(`" + column.toLowerCase() + "`,_utf8mb4'$')") && definition.contains("array");
					} else {
						matches = definition.contains("using gin (\"" + column.toLowerCase() + "\")");
					}
					if (matches) {
						names.add(resultSet.getString("name"));
					}
				}
			}
		}

		return names;
	}

	/*
	 * Returns the plan as text: MySQL possible_keys and key of every row, PostgreSQL the JSON plan.
	 */
	private String explain(String sql, List<Object> bindings) throws Exception {
		// MySQL can default to TREE, which omits the possible_keys and key columns.
		String prefix = mysql ? "EXPLAIN FORMAT=TRADITIONAL " : "EXPLAIN (FORMAT JSON) ";
		StringBuilder plan = new StringBuilder();
		try (Connection connection = sqlEntryManager.getOperationService().getConnection()) {
			if (!mysql) {
				// The session of the connection is returned to the pool, so the setting is reset in finally
				try (Statement statement = connection.createStatement()) {
					statement.execute("SET enable_seqscan = off");
				}
			}

			try {
				try (PreparedStatement statement = connection.prepareStatement(prefix + sql)) {
					for (int i = 0; i < bindings.size(); i++) {
						statement.setObject(i + 1, bindings.get(i));
					}
					try (ResultSet resultSet = statement.executeQuery()) {
						while (resultSet.next()) {
							if (mysql) {
								plan.append(resultSet.getString("possible_keys")).append(',').append(resultSet.getString("key")).append(';');
							} else {
								plan.append(resultSet.getString(1));
							}
						}
					}
				}
			} finally {
				if (!mysql) {
					try (Statement statement = connection.createStatement()) {
						statement.execute("RESET enable_seqscan");
					}
				}
			}
		}

		return plan.toString();
	}

	/*
	 * Keeps the first filter statement on the column which the ORM executes between start and stop:
	 * JSON_CONTAINS on MySQL, the operator @> on PostgreSQL.
	 */
	private static class CapturingListener extends SQLBaseListener {

		private volatile String column;
		private volatile SQLBindings captured;

		void start(String column) {
			this.captured = null;
			this.column = column;
		}

		SQLBindings stop() {
			this.column = null;
			return captured;
		}

		@Override
		public void preExecute(SQLListenerContext context) {
			String currentColumn = column;
			if ((currentColumn == null) || (captured != null)) {
				return;
			}

			String sql = context.getSQL();
			if ((sql != null) && (sql.contains("JSON_CONTAINS") || sql.contains("@>")) && sql.contains(currentColumn)) {
				captured = context.getSQLBindings();
			}
		}

	}

}
