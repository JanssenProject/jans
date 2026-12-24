---
tags:
  - administration
  - reference
  - database
  - remote database
---

# PostgreSQL ORM persistence layer

The recommended PostgreSQL versions are 14.x, 15.x or newer. Before running installation the administrator can pre-install DB and provide credentials to access it or he can select option to install PostgreSQL on same server during setup.

During installation setup generates default **/etc/jans/conf/jans-sql.properties** and creates **jansdb** schema with tables and  initial data set.

![](../../../assets/database-postgresql-tables.jpg)

## Configuration properties

List of specific for PostgreSQL default setting from `jans-sql.properties`:

```
db.schema.name=public

connection.uri=jdbc:postgresql://localhost:5432/jansdb

# Prefix connection.driver-property.key=value will be coverterd to key=value JDBC driver properties
#connection.driver-property.driverProperty=driverPropertyValue


auth.userName=jans
auth.userPassword=CC0NHhtXW78=

# Password hash method
password.encryption.method=SSHA-256

# Connection pool size
connection.pool.max-total=40
connection.pool.max-idle=15
connection.pool.min-idle=5

# Max time needed to create connection pool in milliseconds
connection.pool.create-max-wait-time-millis=20000

# Max wait 20 seconds
connection.pool.max-wait-time-millis=20000

# Allow to evict connection in pool after 30 minutes
connection.pool.min-evictable-idle-time-millis=1800000

# Sets whether objects created for the pool will be validated before being returned from it
#connection.pool.test-on-create=true

# Sets whether objects borrowed from the pool will be validated when they are returned to the pool
#connection.pool.test-on-return=true

```

The rest of properties are static for all other supported DB:

```
binaryAttributes=objectGUID
certificateAttributes=userCertificate
```

## Connection failures and recovery

Each SQL connection pool, for any supported SQL database, pauses the creation of new
physical connections after one fails (a circuit breaker). While the pause lasts, new
attempts fail immediately without calling the database. The pause is about 1 second
after the first failure and doubles after each further failed attempt, to about 2 and
4 seconds and at most 5 seconds. A small random part, at most 10%, is subtracted from
each pause, so pools do not retry at the same moment. After each pause one attempt
tests whether the database is back. A success ends the pause and resets it to 1
second. Connections that are already in the pool remain usable while new ones are
paused.

When the pool validates connections on borrow or on creation
(`connection.pool.test-on-borrow`, which follows `connection.pool.validation-enabled`
and is on by default, or `connection.pool.test-on-create`), a new connection counts
as successful only after it passes the breaker's own validation check. The pool's own
check also runs on the new connection, so a new connection is validated at least
twice. The breaker's check runs `SELECT 1`, or `Connection.isValid(5)` when
`connection.pool.validation-enabled` is false, and has a timeout of 5 seconds. For
`SELECT 1` this is a query timeout, which needs an answer from the database; when the
database or a proxy stops answering, `socketTimeout` (below) ends it. The PostgreSQL
JDBC driver and MySQL Connector/J end `Connection.isValid(5)` after 5 seconds by
themselves. A new connection that fails the check is reported as a connection
failure. This covers a proxy that accepts the login while the
database behind it is down. For the connection pool of the PostgreSQL message
provider the breaker only pauses failed attempts and does not validate new
connections.

To turn this behavior off, set `connection.pool.circuit-breaker-enabled=false`
(default `true`). New connections are then opened as before, with no pause after a
failed attempt and no extra validation of new connections. A failed connection
attempt then raises the driver's own exception. Surrounding whitespace is ignored, and `true` or `false` is accepted
in any case. An absent or empty value keeps the default; any other value is ignored
with a warning in the log, and the breaker remains enabled.

With the breaker on, every failed login is reported as a connection failure, and the
`NATIVE_PERSISTENCE` cache raises `ConnectionException` for it on reads and writes.
Removing an entry only logs the failure. With the breaker on or off, the cache also
treats the database as unavailable when the pool cannot lend a connection: either none
became free within `connection.pool.max-wait-time-millis`, or a new one failed
validation.

With the breaker off, a failed login keeps the driver's own error code. The cache then
recognizes an unavailable database by the SQLState classes 08, 28 and 53, the codes
57P01 to 57P03, and the JDBC connection exception types. Any other refused login, such
as one to a missing database (PostgreSQL `3D000`, MySQL `42000`), does not raise
`ConnectionException`. A lookup then returns nothing and a failed `put` is only logged.
Checks that rely on the cache, such as the replay check for DPoP proofs, can then accept
a request that they should reject. Keep the breaker enabled unless you need new
connections opened without the pause and the extra validation. See
[Cache configuration](../../config-guide/auth-server-config/cache-configuration.md#native-persistence-cache-storage).

The setting applies to the connection pool of the persistence layer. The pool of the PostgreSQL message
provider always has the pause enabled, because its configuration does not offer this
property.

The pause cannot bound an attempt that never returns, such as a database or a proxy
like PgBouncer that stops answering: such an attempt is not a failure, so the pause
does not start. Janssen does not set a default timeout for this. Bound it with JDBC
driver properties, such as the PostgreSQL `loginTimeout` and `socketTimeout`, both in
seconds:

```properties
connection.driver-property.loginTimeout=10
connection.driver-property.socketTimeout=30
```

`connection.pool.max-wait-time-millis` still limits the wait for a free connection from
the pool.

## `doc_id` building rules

In order to support transparency for end applications and allow data migration from one DB to another ORM requires `DN` attribute in each entry. This attribute it also uses to build `doc_id`. Here is example of this `DN` -> `doc_id` conversion:

![](../../../assets/database-postgresql-scope-1.jpg)

`doc_id` is primary key. In order to build unique document identifier ORM uses another unique attribute `DN`. `doc_id` is last `RDN` value.

## Generic tables structure

Each table in **jansdb** PostgreSQL database follow next rules:

1. one table for every **objectClass**
1. has 2 mandatory column `DN` and `doc_id`
1. Index for primary key

![](../../../assets/database-postgresql-scope-index.jpg)


## Data mapping rules

ORM uses **CHARACTER VARYING / TIMESTAMP / INT64 / BYTEA / BOOLEAN / TEXT / JSONB** data types.

![](../../../assets/database-postgresql-scope-schema.jpg)

`JSONB` it uses to store multi-valued attribute values. The generic format of such values is:

```
["value_1", "value_2", ...]

```
If in schema specified in schema that application can do search in multi-valued attribute setup add next indexes for each column:

```
CREATE INDEX IF NOT EXISTS "jansPerson_jsonb_path_query_array_idx"
    ON public."jansPerson" USING gin
    (jsonb_path_query_array("jansExtUid", '$[*]'::jsonpath))
    TABLESPACE pg_default;
```

For user password field ORM on persist/update operations automatically create hash. On authentication ORM compares hashes.

![](../../../assets/database-postgresql-person.jpg)

To store attributes defined in java beans with `@JsonObject` annotation ORM uses **TEXT** column type.

![](../../../assets/database-postgresql-configuration.jpg)

# Java example

This example shows how to use ORM. It opens connection to PostgreSQL DB and add user entry to it:

```
    public static void main(String[] args) {
        // Create Sql entry manager
        SqlEntryManager couchbaseEntryManager = createSqlEntryManager();

        // Create and fill user bean
        SimpleUser newUser = new SimpleUser();
        newUser.setDn(String.format("inum=%s,ou=people,o=jans", System.currentTimeMillis()));
        newUser.setUserId("sample_user_" + System.currentTimeMillis());
        newUser.setUserPassword("test");
        newUser.getCustomAttributes().add(new CustomObjectAttribute("jansAddress", Arrays.asList("London", "Texas", "New York")));
        newUser.getCustomAttributes().add(new CustomObjectAttribute("jansGuid", "test_value"));
        
        // Call ORM API to store entry
        couchbaseEntryManager.persist(newUser);
        
        couchbaseEntryManager.destroy();
    }

    public static SqlEntryManager createSqlEntryManager() {
    	SqlEntryManagerFactory couchbaseEntryManagerFactory = new SqlEntryManagerFactory();
        couchbaseEntryManagerFactory.create();
        Properties connectionProperties = getSampleConnectionProperties();

        SqlEntryManager couchbaseEntryManager = couchbaseEntryManagerFactory.createEntryManager(connectionProperties);

        return couchbaseEntryManager;
    }

    private static Properties getSampleConnectionProperties() {
        Properties connectionProperties = new Properties();

        connectionProperties.put("sql#db.schema.name", "public");
        connectionProperties.put("sql#connection.uri", "jdbc:postgresql://localhost:5432/jansdb");

        connectionProperties.put("sql#auth.userName", "jans");
        connectionProperties.put("sql#auth.userPassword", "secret");
        
        connectionProperties.put("sql#connection.pool.max-total", "300");
        connectionProperties.put("sql#connection.pool.max-idle", "300");

        connectionProperties.put("sql#auth.userName", "jans");
        connectionProperties.put("sql#auth.userPassword", "Secret1!");
        
        // Password hash method
        connectionProperties.put("sql#password.encryption.method", "SSHA-256");
        
        // Max time needed to create connection pool in milliseconds
        connectionProperties.put("sql#connection.pool.create-max-wait-time-millis", "20000");
        
        // Max wait 20 seconds
        connectionProperties.put("sql#connection.pool.max-wait-time-millis", "20000");
        
        // Allow to evict connection in pool after 30 minutes
        connectionProperties.put("sql#connection.pool.min-evictable-idle-time-millis", "1800000");

        connectionProperties.put("sql#binaryAttributes", "objectGUID");
        connectionProperties.put("sql#certificateAttributes", "userCertificate");

        return connectionProperties;
    }
```

More MySQL ORM examples is in [this](https://github.com/JanssenProject/jans/tree/main/jans-orm/integration-test/src/test/java/io/jans/orm/test) test module.
