/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.orm.sql.impl;

import java.io.Serializable;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.querydsl.core.types.Order;
import com.querydsl.core.types.OrderSpecifier;
import com.querydsl.core.types.dsl.Expressions;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.event.DeleteNotifier;
import io.jans.orm.exception.AuthenticationException;
import io.jans.orm.exception.EntryDeleteException;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.InvalidArgumentException;
import io.jans.orm.exception.MappingException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.exception.operation.SearchException;
import io.jans.orm.impl.BaseEntryManager;
import io.jans.orm.impl.GenericKeyConverter;
import io.jans.orm.impl.model.ParsedKey;
import io.jans.orm.impl.model.PreparedInsert;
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
import io.jans.orm.model.SortOrder;
import io.jans.orm.reflect.property.PropertyAnnotation;
import io.jans.orm.reflect.property.Setter;
import io.jans.orm.reflect.util.ReflectHelper;
import io.jans.orm.search.filter.Filter;
import io.jans.orm.TransactionCallback;
import io.jans.orm.sql.model.BatchInsert;
import io.jans.orm.sql.model.ConvertedExpression;
import io.jans.orm.sql.model.SearchReturnDataType;
import io.jans.orm.sql.model.TableMapping;
import io.jans.orm.sql.operation.SqlOperationService;
import io.jans.orm.sql.operation.impl.SqlConnectionProvider;
import io.jans.orm.util.ArrayHelper;
import io.jans.orm.util.StringHelper;

/**
 * SQL Entry Manager
 *
 * @author Yuriy Movchan Date: 01/12/2020
 */
public class SqlEntryManager extends BaseEntryManager<SqlOperationService> implements Serializable {

	private static final String MESSAGE_FAILED_TO_UPDATE_ENTRY = "Failed to update entry: '%s'";

	private static final long serialVersionUID = 2127241817126412574L;

    private static final Logger LOG = LoggerFactory.getLogger(SqlEntryManager.class);

    private static final String JSON_DATA_FORMAT = "yyyy-MM-dd'T'HH:mm:ss.SSS";

    private final SqlFilterConverter filterConverter;

	private static final GenericKeyConverter KEY_CONVERTER = new GenericKeyConverter(false);

    private final List<DeleteNotifier> subscribers;
    
    private final boolean validateAfterUpdate;

    protected SqlEntryManager(SqlOperationService operationService) {
        this.operationService = operationService;
        this.filterConverter = new SqlFilterConverter(operationService);
        subscribers = new LinkedList<DeleteNotifier>();
        this.validateAfterUpdate = operationService.getConnectionProvider().isValidateAfterUpdate();
    }

    @Override
    public boolean destroy() {
        if (this.operationService == null) {
            return true;
        }

        return ((SqlOperationService) this.operationService).destroy();
    }

    public SqlOperationService getOperationService() {
        return ((SqlOperationService) operationService);
    }

    @Override
    public void addDeleteSubscriber(DeleteNotifier subscriber) {
        subscribers.add(subscriber);
    }

    @Override
    public void removeDeleteSubscriber(DeleteNotifier subscriber) {
        subscribers.remove(subscriber);
    }

    @Override
    public boolean mergeIfUnexpired(Object entry, String expirationAttribute) {
        Class<?> type = entry.getClass();
        checkEntryClass(type, false);
        String dn = getDNValue(entry, type).toString();
        String objectClass = getBaseObjectClassForDataOperation(getObjectClasses(entry, type));
        try {
            return getOperationService().updateEntryIfUnexpired(toSQLKey(dn).getKey(), objectClass,
                    buildSqlModifications(objectClass, prepareForceUpdate(entry, dn)),
                    toInternalAttribute(objectClass, expirationAttribute));
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format(MESSAGE_FAILED_TO_UPDATE_ENTRY, dn), ex);
        }
    }

    @Override
    public Void merge(Object entry) {
        Class<?> entryClass = entry.getClass();
        checkEntryClass(entryClass, true);
        if (isSchemaEntry(entryClass)) {
            throw new UnsupportedOperationException("Server doesn't support dynamic schema modifications");
        } else {
            return merge(entry, false, false, null);
        }
    }

    @Override
    protected <T> void updateMergeChanges(String baseDn, T entry, boolean isConfigurationUpdate, Class<?> entryClass, Map<String, AttributeData> attributesFromDbMap,
            List<AttributeDataModification> attributeDataModifications, boolean forceUpdate) {
    	if (forceUpdate) {
    		// SQL ORM can't update objectClass because it select table by objectClass name  
    		return;
    	}

    	// Update object classes if entry contains custom object classes
        if (!isConfigurationUpdate) {
            String[] objectClasses = getObjectClasses(entry, entryClass);
            if (ArrayHelper.isEmpty(objectClasses)) {
                throw new UnsupportedOperationException(String.format("There is no attribute with objectClasses to persist! Entry is invalid: '%s'", entry));
            }

            AttributeData objectClassAttributeData = attributesFromDbMap.get(OBJECT_CLASS.toLowerCase());
            if (objectClassAttributeData == null) {
                throw new UnsupportedOperationException(String.format("There is no attribute with objectClasses in DB! Entry is invalid: '%s'", entry));
            }

            String[] objectClassesFromDb = objectClassAttributeData.getStringValues();
            if (ArrayHelper.isEmpty(objectClassesFromDb)) {
                throw new UnsupportedOperationException(String.format("There is no attribute with objectClasses in DB! Entry is invalid: '%s'", entry));
            }
            
            // We need to check only first element of each array because objectCLass in SQL is single value attribute
            if (!StringHelper.equals(getBaseObjectClass(entryClass, objectClassesFromDb), getBaseObjectClass(entryClass, objectClasses))) {
            	throw new UnsupportedOperationException(String.format("It's not possible to change objectClasses of already persisted entry! Entry is invalid: '%s'", entry));
            }
        }
    }

    @Override
    public void remove(Object entry) {
        Class<?> entryClass = entry.getClass();
        checkEntryClass(entryClass, true);
        if (isSchemaEntry(entryClass)) {
            throw new UnsupportedOperationException("Server doesn't support dynamic schema modifications");
        }

        Object dnValue = getDNValue(entry, entryClass);

        LOG.debug("LDAP entry to remove: '{}'", dnValue.toString());

        remove(dnValue.toString(), entryClass);
    }

    @Override
    protected void persist(String dn, String[] objectClasses, List<AttributeData> attributes, Integer expiration) {
    	String baseObjectClass = getBaseObjectClassForDataOperation(objectClasses);

    	List<AttributeData> resultAttributes = toSqlInsertAttributes(baseObjectClass, attributes);

        // Persist entry
        try {
        	BatchInsert insert = toSqlInsert(dn, baseObjectClass, resultAttributes);

            boolean result = getOperationService().addEntry(insert.getKey(), baseObjectClass, insert.getAttributes());
            if (!result) {
                throw new EntryPersistenceException(String.format("Failed to persist entry: '%s'", dn));
            }
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to persist entry: '%s'", dn), ex);
        }
    }

    /**
     * The SQL backend writes the batch in one transaction with one commit.
     */
    @Override
    public boolean isAtomicBatchSupported() {
        return true;
    }

    /**
     * Inserts all entries in one database transaction. Each entry is mapped as {@link #persist(Object)}
     * maps it; consecutive entries of the same table and columns go to the database as one JDBC batch.
     *
     * @throws InvalidArgumentException more than {@link SqlOperationService#MAX_BATCH_INSERT_SIZE} entries
     */
    @Override
    public void persistBatch(List<?> entries) {
        if (entries == null) {
            throw new MappingException("Entries to persist are null");
        }
        if (entries.isEmpty()) {
            return;
        }
        if (entries.size() > SqlOperationService.MAX_BATCH_INSERT_SIZE) {
            throw new InvalidArgumentException(String.format("Batch of %d entries exceeds the maximum of %d entries",
                    entries.size(), SqlOperationService.MAX_BATCH_INSERT_SIZE));
        }

        // Map every entry before the first database call: a mapping error stores nothing
        List<BatchInsert> inserts = new ArrayList<>(entries.size());
        for (Object entry : entries) {
            PreparedInsert preparedInsert = prepareInsert(entry);
            String dn = preparedInsert.getDn();
            String baseObjectClass = getBaseObjectClassForDataOperation(preparedInsert.getObjectClasses());

            List<AttributeData> resultAttributes = toSqlInsertAttributes(baseObjectClass, preparedInsert.getAttributes());
            try {
                inserts.add(toSqlInsert(dn, baseObjectClass, resultAttributes));
            } catch (Exception ex) {
                throw new EntryPersistenceException(String.format("Failed to persist entry: '%s'", dn), ex);
            }
        }

        try {
            getOperationService().addEntriesInTransaction(inserts);
        } catch (DuplicateEntryException ex) {
            throw new EntryPersistenceException(String.format("Failed to persist batch of %d entries: %s", inserts.size(), ex.getMessage()), ex);
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to persist batch of %d entries", inserts.size()), ex);
        }
    }

    @Override
    public boolean isTransactionSupported(String primaryKey) {
        return true;
    }

    /**
     * Runs the callback in one transaction on one pooled connection bound to the calling thread.
     */
    @Override
    public <T> T executeInTransaction(String primaryKey, TransactionCallback<T> callback) {
        try {
            return getOperationService().executeInTransaction(callback);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new EntryPersistenceException("Transaction failed", ex);
        }
    }

    /**
     * Reads the entry with {@code SELECT ... FOR UPDATE} inside the transaction bound to the calling thread.
     */
    @Override
    public <T> T findForUpdate(Class<T> entryClass, Object primaryKey) {
        if (StringHelper.isEmptyString(primaryKey)) {
            throw new MappingException("DN to find entry is null");
        }
        if (!getOperationService().isInTransaction()) {
            throw new IllegalStateException("findForUpdate requires an active transaction");
        }

        checkEntryClass(entryClass, true);
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        String[] ldapReturnAttributes = getAttributes(null, propertiesAnnotations, false);
        String baseObjectClass = getBaseObjectClassForDataOperation(getTypeObjectClasses(entryClass));
        String dn = primaryKey.toString();

        List<AttributeData> attributes;
        try {
            attributes = getOperationService().lookupForUpdate(toSQLKey(dn).getKey(), baseObjectClass,
                    toInternalAttributes(baseObjectClass, ldapReturnAttributes));
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find entry for update: '%s'", dn), ex);
        }

        if (attributes == null) {
            return null;
        }

        Map<String, List<AttributeData>> entriesAttributes = new LinkedHashMap<>();
        entriesAttributes.put(dn, new ArrayList<>(attributes));
        List<T> entries = createEntities(entryClass, propertiesAnnotations, entriesAttributes);

        return entries.isEmpty() ? null : entries.get(0);
    }

    /**
     * Reads the entries with {@code WHERE doc_id IN (...)}, at most
     * {@link SqlOperationService#LOOKUP_BY_KEYS_CHUNK_SIZE} DNs per statement, and maps them as
     * {@code find} does.
     */
    @Override
    public <T> Map<String, T> findByDns(Class<T> entryClass, Collection<String> dns) {
        if (dns == null) {
            throw new MappingException("DNs to find entries are null");
        }

        Map<String, String> keysByDn = new LinkedHashMap<>();
        for (String dn : dns) {
            if (StringHelper.isEmpty(dn)) {
                throw new MappingException("DN to find entry is null");
            }
            if (!keysByDn.containsKey(dn)) {
                keysByDn.put(dn, toSQLKey(dn).getKey());
            }
        }

        if (keysByDn.isEmpty()) {
            return new LinkedHashMap<>();
        }

        checkEntryClass(entryClass, true);
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        String[] ldapReturnAttributes = getAttributes(null, propertiesAnnotations, false);
        String baseObjectClass = getBaseObjectClassForDataOperation(getTypeObjectClasses(entryClass));

        Map<String, List<AttributeData>> attributesByKey;
        try {
            attributesByKey = getOperationService().lookupByKeys(baseObjectClass, new LinkedHashSet<>(keysByDn.values()),
                    toInternalAttributes(baseObjectClass, ldapReturnAttributes));
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find %d entries by DNs", keysByDn.size()), ex);
        }

        Map<String, List<AttributeData>> entriesAttributes = new LinkedHashMap<>();
        for (Map.Entry<String, String> keyByDn : keysByDn.entrySet()) {
            List<AttributeData> attributes = attributesByKey.get(keyByDn.getValue());
            if (attributes != null) {
                entriesAttributes.put(keyByDn.getKey(), new ArrayList<>(attributes));
            }
        }

        Map<String, T> result = new LinkedHashMap<>();
        if (entriesAttributes.isEmpty()) {
            return result;
        }

        // createEntities sets the @DN property to the map key, which is the DN as passed
        Map<String, T> entriesByDn = new HashMap<>();
        for (T entry : createEntities(entryClass, propertiesAnnotations, entriesAttributes)) {
            entriesByDn.put(String.valueOf(getDNValue(entry, entryClass)), entry);
        }

        for (String dn : entriesAttributes.keySet()) {
            T entry = entriesByDn.get(dn);
            if (entry != null) {
                result.put(dn, entry);
            }
        }

        return result;
    }

    private List<AttributeData> toSqlInsertAttributes(String baseObjectClass, List<AttributeData> attributes) {
    	ArrayList<AttributeData> resultAttributes = new ArrayList<>(attributes.size() + 1);
        for (AttributeData attribute : attributes) {
            String attributeName = attribute.getName();
            Object[] attributeValues = attribute.getValues();
            Boolean multiValued = attribute.getMultiValued();

            if (ArrayHelper.isNotEmpty(attributeValues) && (attributeValues[0] != null)) {
            	Object[] realValues = attributeValues;

            	// We need to store only one objectClass value in SQL
                if (StringHelper.equalsIgnoreCase(SqlOperationService.OBJECT_CLASS, attributeName)) {
                	if (!ArrayHelper.isEmpty(realValues)) {
                		realValues = new Object[] { realValues[0] };
                		multiValued = false;
                	}
                }

            	// Process userPassword 
                if (StringHelper.equalsIgnoreCase(SqlOperationService.USER_PASSWORD, attributeName)) {
                    realValues = getOperationService().createStoragePassword(StringHelper.toStringArray(attributeValues), attribute);
                }

                escapeValues(realValues);

                AttributeData resultAttributeData;
                if (Boolean.TRUE.equals(multiValued)) {
                	resultAttributeData = new AttributeData(toInternalAttribute(baseObjectClass, attributeName), realValues, multiValued, attribute.getJsonValue(), attribute.getBinaryValue());
                } else {
                	resultAttributeData = new AttributeData(toInternalAttribute(baseObjectClass, attributeName), realValues[0]);
                	resultAttributeData.setJsonValue(attribute.getJsonValue());
                	resultAttributeData.setBinaryValue(attribute.getBinaryValue());
                }

                resultAttributes.add(resultAttributeData);
            }
        }

        return resultAttributes;
    }

    private BatchInsert toSqlInsert(String dn, String baseObjectClass, List<AttributeData> resultAttributes) {
    	ParsedKey parsedKey = toSQLKey(dn);

    	List<AttributeData> insertAttributes = new ArrayList<>(resultAttributes.size() + 2);
    	insertAttributes.addAll(resultAttributes);
    	insertAttributes.add(new AttributeData(SqlOperationService.DN, dn));
    	insertAttributes.add(new AttributeData(SqlOperationService.DOC_ID, parsedKey.getKey()));

    	return new BatchInsert(dn, parsedKey.getKey(), baseObjectClass, insertAttributes);
    }

    @Override
    public void merge(String dn, String[] objectClasses, List<AttributeDataModification> attributeDataModifications, Integer expirationValue) {
    	String baseObjectClass = getBaseObjectClassForDataOperation(objectClasses);

        // Update entry
        try {
            List<AttributeDataModification> modifications = buildSqlModifications(baseObjectClass, attributeDataModifications);

            if (modifications.size() > 0) {
                boolean result = getOperationService().updateEntry(toSQLKey(dn).getKey(), baseObjectClass, modifications);
                if (!result) {
                    throw new EntryPersistenceException(String.format(MESSAGE_FAILED_TO_UPDATE_ENTRY, dn));
                }
            }
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format(MESSAGE_FAILED_TO_UPDATE_ENTRY, dn), ex);
        }
    }

    @Override
    protected boolean mergeWithVersion(String dn, String[] objectClasses, List<AttributeDataModification> attributeDataModifications,
            Integer expiration, String versionAttributeName, Object expectedVersionValue, Object newVersionValue) {
    	String baseObjectClass = getBaseObjectClassForDataOperation(objectClasses);

        try {
            List<AttributeDataModification> modifications = buildSqlModifications(baseObjectClass, attributeDataModifications);
            String internalVersionAttributeName = toInternalAttribute(baseObjectClass, versionAttributeName);

            // Unlike merge(), this call must never be skipped for an empty diff -- the version
            // bump (and therefore the CAS check) always has to reach the database.
            return getOperationService().updateEntryWithVersion(toSQLKey(dn).getKey(), baseObjectClass, modifications,
                    internalVersionAttributeName, expectedVersionValue);
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format(MESSAGE_FAILED_TO_UPDATE_ENTRY, dn), ex);
        }
    }

    private List<AttributeDataModification> buildSqlModifications(String baseObjectClass,
            List<AttributeDataModification> attributeDataModifications) {
        List<AttributeDataModification> modifications = new ArrayList<AttributeDataModification>(attributeDataModifications.size());
        for (AttributeDataModification attributeDataModification : attributeDataModifications) {
            AttributeData attribute = attributeDataModification.getAttribute();
            AttributeData oldAttribute = attributeDataModification.getOldAttribute();

            String attributeName = null;
            Object[] attributeValues = null;
            Boolean multiValued = null;
            Boolean jsonValue = null;
            Boolean binaryValue = null;
            if (attribute != null) {
                attributeName = attribute.getName();
                attributeValues = attribute.getValues();
                multiValued = attribute.getMultiValued();
                jsonValue = attribute.getJsonValue();
                binaryValue = attribute.getBinaryValue();
            }

            String oldAttributeName = null;
            Object[] oldAttributeValues = null;
            if (oldAttribute != null) {
                oldAttributeName = oldAttribute.getName();
                oldAttributeValues = oldAttribute.getValues();
            }

            AttributeDataModification modification = null;
            AttributeModificationType modificationType = attributeDataModification.getModificationType();
			if ((AttributeModificationType.ADD == modificationType) ||
            	(AttributeModificationType.FORCE_UPDATE == modificationType)) {
                modification = createModification(attribute, modificationType, toInternalAttribute(baseObjectClass, attributeName), multiValued, jsonValue, binaryValue, attributeValues);
            } else {
                if ((AttributeModificationType.REMOVE == modificationType)) {
            		// REMOVE for already empty table cells not reaches this method. For entities with
            		// forceUpdate DB state is unknown, hence REMOVE should set null to table cell
            		modification = createModification(attribute, AttributeModificationType.REMOVE, toInternalAttribute(baseObjectClass, oldAttributeName), multiValued, jsonValue, binaryValue, oldAttributeValues);
                } else if ((AttributeModificationType.REPLACE == modificationType)) {
                    modification = createModification(attribute, AttributeModificationType.REPLACE, toInternalAttribute(baseObjectClass, attributeName), multiValued, jsonValue, binaryValue, attributeValues);
                }
            }

            if (modification != null) {
                modifications.add(modification);
            }
        }

        return modifications;
    }

    @Override
    public <T> void removeByDn(String dn, String[] objectClasses) {
    	if (ArrayHelper.isEmpty(objectClasses)) {
    		throw new UnsupportedOperationException("Entry class is manadatory for remove operation!");
    	}

		// Remove entry
        try {
            for (DeleteNotifier subscriber : subscribers) {
                subscriber.onBeforeRemove(dn, objectClasses);
            }
            getOperationService().delete(toSQLKey(dn).getKey(), getBaseObjectClass(objectClasses));
            notifyAfterRemove(dn, objectClasses);
        } catch (Exception ex) {
            throw new EntryDeleteException(String.format("Failed to remove entry: '%s'", dn), ex);
        }
    }

    /*
     * Subscribers learn about a removal only once it is durable: inside a transaction the notification
     * waits for the commit and is dropped on rollback.
     */
    private void notifyAfterRemove(String dn, String[] objectClasses) {
        final String[] removedObjectClasses = objectClasses.clone();
        getOperationService().runAfterCommit(() -> {
            for (DeleteNotifier subscriber : subscribers) {
                subscriber.onAfterRemove(dn, removedObjectClasses);
            }
        });
    }

    @Override
    public <T> void removeRecursivelyFromDn(String dn, String[] objectClasses) {
    	if (ArrayHelper.isEmpty(objectClasses)) {
    		throw new UnsupportedOperationException("Entry class is manadatory for recursive remove operation!");
    	}

		try {
            for (DeleteNotifier subscriber : subscribers) {
                subscriber.onBeforeRemove(dn, objectClasses);
            }
            getOperationService().deleteRecursively(toSQLKey(dn).getKey(), getBaseObjectClass(objectClasses));
            notifyAfterRemove(dn, objectClasses);
        } catch (Exception ex) {
            throw new EntryDeleteException(String.format("Failed to remove entry: '%s'", dn), ex);
        }
    }

    @Override
	public <T> int remove(String dn, Class<T> entryClass, Filter filter, int count) {
		if (StringHelper.isEmptyString(dn)) {
			throw new MappingException("Base DN to delete entries is null");
		}

		// Remove entries by filter
		return removeImpl(dn, entryClass, filter, count);
	}

    protected <T> int removeImpl(String dn, Class<T> entryClass, Filter filter, int count) {
        // Check entry class
        checkEntryClass(entryClass, false);
        String[] objectClasses = getTypeObjectClasses(entryClass);

        Filter searchFilter;
        if (objectClasses.length > 0) {
			LOG.trace("Filter: {}", filter);
			searchFilter = addObjectClassFilter(filter, objectClasses);
        } else {
            throw new EntryDeleteException(String.format("Failed to delete entries with DN: '%s', filter: '%s' because objectClass is not specified", dn, filter));
        }

        // Find entries
        LOG.trace("-------------------------------------------------------");
        LOG.trace("Filter: {}", filter);
        LOG.trace("objectClasses count: {} ", objectClasses.length);
        LOG.trace("objectClasses: {}", objectClasses.toString());
        LOG.trace("Search filter: {}", searchFilter);

		// Prepare properties types to allow build filter properly
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        Map<String, PropertyAnnotation> propertiesAnnotationsMap = prepareEntryPropertiesTypes(entryClass, propertiesAnnotations);

        String key = toSQLKey(dn).getKey();

        ConvertedExpression convertedExpression;
		try {
			convertedExpression = toSqlFilterWithEmptyAlias(key, getBaseObjectClass(entryClass, objectClasses), searchFilter, propertiesAnnotationsMap);
		} catch (SearchException ex) {
            throw new EntryDeleteException(String.format("Failed to convert filter '%s' to expression", searchFilter), ex);
		}

        try {
        	int processed = (int) getOperationService().delete(key, getBaseObjectClass(entryClass, objectClasses), convertedExpression, count);
        	
        	return processed;
        } catch (Exception ex) {
            throw new EntryDeleteException(String.format("Failed to delete entries with key: '%s', expression: '%s'", key, convertedExpression), ex);
        }
    }

	@Override
    protected List<AttributeData> find(String dn, String[] objectClasses, Map<String, PropertyAnnotation> propertiesAnnotationsMap, String... ldapReturnAttributes) {
    	String baseObjectClass = getBaseObjectClassForDataOperation(objectClasses);

        try {
            // Load entry
            ParsedKey keyWithInum = toSQLKey(dn);
            List<AttributeData> result = getOperationService().lookup(keyWithInum.getKey(), baseObjectClass, toInternalAttributes(baseObjectClass, ldapReturnAttributes));
            if (result != null) {
                return result;
            }
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find entry: '%s'", dn), ex);
        }

        throw new EntryPersistenceException(String.format("Failed to find entry: '%s'", dn));
    }

    @Override
    public <T> List<T> findEntries(String baseDN, Class<T> entryClass, Filter filter, SearchScope scope, String[] ldapReturnAttributes,
                                   BatchOperation<T> batchOperation, int start, int count, int chunkSize) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }

        PagedResult<EntryData> searchResult = findEntriesImpl(baseDN, entryClass, filter, scope, ldapReturnAttributes, null, null, batchOperation,
        		SearchReturnDataType.SEARCH, start, count, chunkSize);
        if (searchResult.getEntriesCount() == 0) {
            return new ArrayList<T>(0);
        }

        List<T> entries = createEntities(baseDN, entryClass, searchResult);

        return entries;
    }

    @Override
    public <T> List<T> findEntries(String baseDN, Class<T> entryClass, Filter filter, String[] ldapReturnAttributes, String sortBy,
            SortOrder sortOrder, int start, int count, int chunkSize) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }

        PagedResult<EntryData> searchResult = findEntriesImpl(baseDN, entryClass, filter, SearchScope.SUB, ldapReturnAttributes, sortBy, sortOrder,
                false, null, SearchReturnDataType.SEARCH, start, count, chunkSize);
        if (searchResult.getEntriesCount() == 0) {
            return new ArrayList<T>(0);
        }

        return createEntities(baseDN, entryClass, searchResult);
    }

    @Override
    public <T> PagedResult<T> findPagedEntries(String baseDN, Class<T> entryClass, Filter filter, String[] ldapReturnAttributes, String sortBy,
            SortOrder sortOrder, int start, int count, int chunkSize) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }

        PagedResult<EntryData> searchResult = findEntriesImpl(baseDN, entryClass, filter, SearchScope.SUB, ldapReturnAttributes, sortBy, sortOrder,
                null, SearchReturnDataType.SEARCH_COUNT, start, count, chunkSize);

        PagedResult<T> result = new PagedResult<T>();
        result.setEntriesCount(searchResult.getEntriesCount());
        result.setStart(searchResult.getStart());
        result.setTotalEntriesCount(searchResult.getTotalEntriesCount());

        if (searchResult.getEntriesCount() == 0) {
            result.setEntries(new ArrayList<T>(0));
            return result;
        }

        List<T> entries = createEntities(baseDN, entryClass, searchResult);
        result.setEntries(entries);

        return result;
    }

    protected <T> PagedResult<EntryData> findEntriesImpl(String baseDN, Class<T> entryClass, Filter filter, SearchScope scope,
            String[] ldapReturnAttributes, String sortBy, SortOrder sortOrder, BatchOperation<T> batchOperation, SearchReturnDataType returnDataType, int start,
            int count, int chunkSize) {
        return findEntriesImpl(baseDN, entryClass, filter, scope, ldapReturnAttributes, sortBy, sortOrder, true, batchOperation, returnDataType, start,
                count, chunkSize);
    }

    @SuppressWarnings("java:S107")
    protected <T> PagedResult<EntryData> findEntriesImpl(String baseDN, Class<T> entryClass, Filter filter, SearchScope scope,
            String[] ldapReturnAttributes, String sortBy, SortOrder sortOrder, boolean applyDefaultSort, BatchOperation<T> batchOperation,
            SearchReturnDataType returnDataType, int start, int count, int chunkSize) {
        // Check entry class
        checkEntryClass(entryClass, false);
        String[] objectClasses = getTypeObjectClasses(entryClass);

        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        String[] currentLdapReturnAttributes = ldapReturnAttributes;
        if (ArrayHelper.isEmpty(currentLdapReturnAttributes)) {
            currentLdapReturnAttributes = getAttributes(null, propertiesAnnotations, false);
        }

        Filter searchFilter;
        if (objectClasses.length > 0) {
        	 LOG.trace("Filter: {}", filter);
            searchFilter = addObjectClassFilter(filter, objectClasses);
        } else {
            searchFilter = filter;
        }

        // Find entries
        LOG.trace("-------------------------------------------------------");
        LOG.trace("Filter: {}", filter);
        LOG.trace("objectClasses count: {} ", objectClasses.length);
        LOG.trace("objectClasses: {}", ArrayHelper.toString(objectClasses));
        LOG.trace("Search filter: {}", searchFilter);

        // Prepare default sort. An explicit sort can replace it: a trailing default sort key makes the database sort
        // all matching rows instead of reading them in index order
        OrderSpecifier<?>[] defaultSort = (applyDefaultSort || StringHelper.isEmpty(sortBy)) ? getDefaultSort(entryClass) : null;

        if (StringHelper.isNotEmpty(sortBy)) {
            OrderSpecifier<?> requestedSort = buildSort(sortBy, sortOrder);

            if (ArrayHelper.isEmpty(defaultSort)) {
                defaultSort = new OrderSpecifier[] { requestedSort };
            } else { 
                defaultSort = ArrayHelper.arrayMerge(new OrderSpecifier[] { requestedSort }, defaultSort);
            }
        }

		// Prepare properties types to allow build filter properly
        Map<String, PropertyAnnotation> propertiesAnnotationsMap = prepareEntryPropertiesTypes(entryClass, propertiesAnnotations);

        String key = toSQLKey(baseDN).getKey();

        ConvertedExpression convertedExpression;
		try {
			convertedExpression = toSqlFilter(key, getBaseObjectClass(entryClass, objectClasses), searchFilter, propertiesAnnotationsMap);
		} catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to convert filter '%s' to expression", searchFilter));
		}

        PagedResult<EntryData> searchResult = null;
        try {
            SqlBatchOperationWraper<T> batchOperationWraper = null;
            if (batchOperation != null) {
                batchOperationWraper = new SqlBatchOperationWraper<T>(batchOperation, this, entryClass, propertiesAnnotations);
            }
            searchResult = searchImpl(key, getBaseObjectClass(entryClass, objectClasses), convertedExpression, scope, currentLdapReturnAttributes,
                    defaultSort, batchOperationWraper, returnDataType, start, count, chunkSize);

            if (searchResult == null) {
                throw new EntryPersistenceException(String.format("Failed to find entries with key: '%s', expression: '%s'", key, convertedExpression));
            }

            return searchResult;
        } catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to find entries with key: '%s'", key), ex);
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find entries with key: '%s', expression: '%s'", key, toExpressionForException(convertedExpression, searchFilter)), ex);
        }
    }

	private String toExpressionForException(ConvertedExpression convertedExpression, Filter searchFilter) {
		String result = searchFilter.toString();
		try {
			result = convertedExpression.toString();
		} catch (Exception ex) {
			// QueryDSL can't convert filter
			LOG.error("QueryDSL can't build query based on filter: '{}'", result);
		}

		return result;
	}

	@Override
    protected <T> boolean contains(String baseDN, String[] objectClasses, Class<T> entryClass, List<PropertyAnnotation> propertiesAnnotations, Filter filter, String[] ldapReturnAttributes) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to check contain entries is null");
        }

        // Create filter
        Filter searchFilter;
        if (objectClasses.length > 0) {
            searchFilter = addObjectClassFilter(filter, objectClasses);
        } else {
            searchFilter = filter;
        }

		// Prepare properties types to allow build filter properly
        Map<String, PropertyAnnotation> propertiesAnnotationsMap = prepareEntryPropertiesTypes(entryClass, propertiesAnnotations);

        String key = toSQLKey(baseDN).getKey();

        ConvertedExpression convertedExpression;
		try {
			convertedExpression = toSqlFilter(key, getBaseObjectClass(entryClass, objectClasses), searchFilter, propertiesAnnotationsMap);
		} catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to convert filter '%s' to expression", searchFilter));
		}

        PagedResult<EntryData> searchResult = null;
        try {
            searchResult = searchImpl(key, getBaseObjectClass(entryClass, objectClasses), convertedExpression, SearchScope.SUB, ldapReturnAttributes, null,
                    null, SearchReturnDataType.SEARCH, 0, 1, 0);
            if (searchResult == null) {
                throw new EntryPersistenceException(String.format("Failed to find entry with baseDN: '%s', filter: '%s'", baseDN, searchFilter));
            }
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find entry with baseDN: '%s', filter: '%s'", baseDN, searchFilter), ex);
        }

        return (searchResult != null) && (searchResult.getEntriesCount() > 0);
    }

	private <O> PagedResult<EntryData> searchImpl(String key, String objectClass, ConvertedExpression expression, SearchScope scope, String[] attributes, OrderSpecifier<?>[] orderBy,
            SqlBatchOperationWraper<O> batchOperationWraper, SearchReturnDataType returnDataType, int start, int count, int pageSize) throws SearchException {
		return getOperationService().search(key, objectClass, expression, scope, toInternalAttributes(objectClass, attributes), orderBy, batchOperationWraper, returnDataType, start, count, pageSize);
	}

    @Override
    public <T> PagedResult<EntryData> findAggregatedEntries(String baseDN, Class<T> entryClass, Filter filter,
            SearchProjection projection, int start, int count) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }
        if (projection == null) {
            throw new MappingException("Projection to find entries is null");
        }

        return findAggregatedEntriesImpl(baseDN, entryClass, filter, projection, SearchReturnDataType.SEARCH_COUNT, start, count);
    }

    @Override
    public <T> List<T> findDistinctEntries(String baseDN, Class<T> entryClass, Filter filter,
            SearchProjection projection, int start, int count) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }
        if ((projection == null) || !projection.isDistinct() || projection.hasAggregates()) {
            throw new MappingException("findDistinctEntries requires a distinct-only projection");
        }

        PagedResult<EntryData> searchResult = findAggregatedEntriesImpl(baseDN, entryClass, filter, projection,
                SearchReturnDataType.SEARCH, start, count);

        return createProjectionEntities(entryClass, searchResult.getEntries());
    }

    protected <T> PagedResult<EntryData> findAggregatedEntriesImpl(String baseDN, Class<T> entryClass, Filter filter,
            SearchProjection projection, SearchReturnDataType returnDataType, int start, int count) {
        checkEntryClass(entryClass, false);
        String[] objectClasses = getTypeObjectClasses(entryClass);
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);

        Filter searchFilter;
        if (objectClasses.length > 0) {
            searchFilter = addObjectClassFilter(filter, objectClasses);
        } else {
            searchFilter = filter;
        }

        Map<String, PropertyAnnotation> propertiesAnnotationsMap = prepareEntryPropertiesTypes(entryClass, propertiesAnnotations);

        String key = toSQLKey(baseDN).getKey();

        ConvertedExpression convertedExpression;
        try {
            convertedExpression = toSqlFilter(key, getBaseObjectClass(entryClass, objectClasses), searchFilter, propertiesAnnotationsMap);
        } catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to convert filter '%s' to expression", searchFilter), ex);
        }

        // Deliberately no default sort and no default return attributes: both would violate
        // strict GROUP BY modes; ordering is derived from the projection itself
        try {
            PagedResult<EntryData> searchResult = getOperationService().searchAggregated(key,
                    getBaseObjectClass(entryClass, objectClasses), convertedExpression, projection, returnDataType, start, count);

            if (searchResult == null) {
                throw new EntryPersistenceException(String.format("Failed to find aggregated entries with key: '%s', expression: '%s'", key, convertedExpression));
            }

            return searchResult;
        } catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to find aggregated entries with key: '%s'", key), ex);
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find aggregated entries with key: '%s', expression: '%s'", key, toExpressionForException(convertedExpression, searchFilter)), ex);
        }
    }

    private <T> List<T> createProjectionEntities(Class<T> entryClass, List<EntryData> rows) {
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);

        // Projection rows have no DN; key them synthetically for bean creation and erase the DN afterwards
        Map<String, List<AttributeData>> entriesAttributes = new LinkedHashMap<String, List<AttributeData>>(rows.size());
        int rowIndex = 0;
        for (EntryData row : rows) {
            entriesAttributes.put("_row_" + rowIndex++, row.getAttributeData());
        }

        List<T> entries = createEntities(entryClass, propertiesAnnotations, entriesAttributes, false);

        Setter dnSetter = getSetter(entryClass, getDNPropertyName(entryClass));
        for (T entry : entries) {
            dnSetter.set(entry, null);
        }

        return entries;
    }

    protected <T> List<T> createEntities(String baseDN, Class<T> entryClass, PagedResult<EntryData> searchResult) {
        ParsedKey keyWithInum = toSQLKey(baseDN);
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        List<T> entries = createEntities(entryClass, propertiesAnnotations, keyWithInum,
                searchResult.getEntries().toArray(new EntryData[searchResult.getEntriesCount()]));

        return entries;
    }

    protected <T> List<T> createEntities(Class<T> entryClass, List<PropertyAnnotation> propertiesAnnotations, ParsedKey baseDn,
    		EntryData ... searchResultEntries) {
        List<T> result = new ArrayList<T>(searchResultEntries.length);
        Map<String, List<AttributeData>> entriesAttributes = new LinkedHashMap<String, List<AttributeData>>(100);

        int count = 0;
        for (int i = 0; i < searchResultEntries.length; i++) {
            count++;
            EntryData entryData = searchResultEntries[i];
            
            AttributeData attributeDataDn = entryData.getAttributeData(SqlOperationService.DN);
            if ((attributeDataDn == null) || (attributeDataDn.getValue() == null)) {
                throw new MappingException("Failed to convert EntryData to Entry because DN is missing");
            }

            entriesAttributes.put(attributeDataDn.getValue().toString(), entryData.getAttributeData());

            // Remove reference to allow java clean up object
            searchResultEntries[i] = null;

            // Allow java to clean up temporary objects
            if (count >= 100) {
                List<T> currentResult = createEntities(entryClass, propertiesAnnotations, entriesAttributes);
                result.addAll(currentResult);

                entriesAttributes = new LinkedHashMap<String, List<AttributeData>>(100);
                count = 0;
            }
        }

        List<T> currentResult = createEntities(entryClass, propertiesAnnotations, entriesAttributes);
        result.addAll(currentResult);

        return result;
    }

    @Override
    public <T> boolean authenticate(String baseDN, Class<T> entryClass, String userName, String password) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }

        // Check entry class
        checkEntryClass(entryClass, false);
        String[] objectClasses = getTypeObjectClasses(entryClass);
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        
        // Find entries
        Filter searchFilter = Filter.createEqualityFilter(Filter.createLowercaseFilter(SqlOperationService.UID), StringHelper.toLowerCase(userName));
        if (objectClasses.length > 0) {
            searchFilter = addObjectClassFilter(searchFilter, objectClasses);
        }

        // Prepare properties types to allow build filter properly
        Map<String, PropertyAnnotation> propertiesAnnotationsMap = prepareEntryPropertiesTypes(entryClass, propertiesAnnotations);

        String key = toSQLKey(baseDN).getKey();

        ConvertedExpression convertedExpression;
		try {
			convertedExpression = toSqlFilter(key, getBaseObjectClass(entryClass, objectClasses), searchFilter, propertiesAnnotationsMap);
		} catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to convert filter '%s' to expression", searchFilter));
		}

		try {
            PagedResult<EntryData> searchResult = searchImpl(key, getBaseObjectClass(entryClass, objectClasses), convertedExpression,
                    SearchScope.SUB, SqlOperationService.UID_ARRAY, null, null, SearchReturnDataType.SEARCH, 0, 1, 1);
            if ((searchResult == null) || (searchResult.getEntriesCount() != 1)) {
                return false;
            }

            AttributeData attributeData = searchResult.getEntries().get(0).getAttributeData(SqlOperationService.DN);
            if ((attributeData == null) || (attributeData.getValue() == null)) {
                throw new AuthenticationException("Failed to find user DN in entry: '%s'");
            }

            String bindDn = attributeData.getValue().toString();

            return authenticate(bindDn, entryClass, password);
        } catch (SearchException ex) {
            throw new AuthenticationException(String.format("Failed to find user DN: '%s'", userName), ex);
        } catch (Exception ex) {
            throw new AuthenticationException(String.format("Failed to authenticate user: '%s'", userName), ex);
        }
    }

    @Override
    @Deprecated
    public boolean authenticate(String bindDn, String password) {
    	return authenticate(bindDn, null, password);
    }

    @Override
    public <T> boolean authenticate(String bindDn, Class<T> entryClass, String password) {
    	if (entryClass == null) {
    		throw new UnsupportedOperationException("Entry class is manadatory for authenticate operation!");
    	}

    	// Check entry class
		checkEntryClass(entryClass, false);
		String[] objectClasses = getTypeObjectClasses(entryClass);

    	try {
            return getOperationService().authenticate(toSQLKey(bindDn).getKey(), escapeValue(password), getBaseObjectClass(entryClass, objectClasses));
        } catch (Exception ex) {
            throw new AuthenticationException(String.format("Failed to authenticate DN: '%s'", bindDn), ex);
        }
    }

    @Override
    public <T> int countEntries(String baseDN, Class<T> entryClass, Filter filter) {
        return countEntries(baseDN, entryClass, filter, SearchScope.SUB);
    }

    @Override
    public <T> int countEntries(String baseDN, Class<T> entryClass, Filter filter, SearchScope scope) {
        if (StringHelper.isEmptyString(baseDN)) {
            throw new MappingException("Base DN to find entries is null");
        }

        // Check entry class
        checkEntryClass(entryClass, false);
        String[] objectClasses = getTypeObjectClasses(entryClass);
        List<PropertyAnnotation> propertiesAnnotations = getEntryPropertyAnnotations(entryClass);
        
        // Find entries
        Filter searchFilter;
        if (objectClasses.length > 0) {
            searchFilter = addObjectClassFilter(filter, objectClasses);
        } else {
            searchFilter = filter;
        }

		// Prepare properties types to allow build filter properly
        Map<String, PropertyAnnotation> propertiesAnnotationsMap = prepareEntryPropertiesTypes(entryClass, propertiesAnnotations);

        String key = toSQLKey(baseDN).getKey();

        ConvertedExpression convertedExpression;
		try {
			convertedExpression = toSqlFilter(key, getBaseObjectClass(entryClass, objectClasses), searchFilter, propertiesAnnotationsMap);
		} catch (SearchException ex) {
            throw new EntryPersistenceException(String.format("Failed to convert filter '%s' to expression", searchFilter));
		}

        PagedResult<EntryData> searchResult;
        try {
            searchResult = searchImpl(key, getBaseObjectClass(entryClass, objectClasses), convertedExpression, scope, null, null,
                    null, SearchReturnDataType.COUNT, 0, 0, 0);
        } catch (Exception ex) {
            throw new EntryPersistenceException(
                    String.format("Failed to calculate the number of entries with baseDN: '%s', filter: '%s'", baseDN, searchFilter), ex);
        }

        return searchResult.getTotalEntriesCount();
    }

    private AttributeDataModification createModification(final AttributeData attribute, final AttributeModificationType type, final String attributeName, final Boolean multiValued, final Boolean jsonValue, final Boolean binaryValue, final Object... attributeValues) {
        String realAttributeName = attributeName;

        Object[] realValues = attributeValues;
        if (StringHelper.equalsIgnoreCase(SqlOperationService.USER_PASSWORD, realAttributeName)) {
            realValues = getOperationService().createStoragePassword(StringHelper.toStringArray(attributeValues), attribute);
        }

        escapeValues(realValues);

        if (Boolean.TRUE.equals(multiValued)) {
            return new AttributeDataModification(type, new AttributeData(realAttributeName, realValues, multiValued, jsonValue, binaryValue));
        } else {
        	if ((realValues == null) || (realValues.length == 0)) {
                return new AttributeDataModification(type, new AttributeData(realAttributeName, null));
        	}
            return new AttributeDataModification(type, new AttributeData(realAttributeName, realValues[0], null, jsonValue, binaryValue));
        }
    }

    protected OrderSpecifier<?> buildSort(String sortBy, SortOrder sortOrder) {
    	OrderSpecifier<?> requestedSort = null;
        if (SortOrder.DESCENDING == sortOrder) {
            requestedSort = new OrderSpecifier(Order.DESC, Expressions.stringPath(sortBy));
        } else if (SortOrder.ASCENDING == sortOrder) {
            requestedSort = new OrderSpecifier(Order.ASC, Expressions.stringPath(sortBy));
        } else {
            requestedSort = new OrderSpecifier(Order.ASC, Expressions.stringPath(sortBy));
        }
        return requestedSort;
    }

    protected <T> OrderSpecifier[] getDefaultSort(Class<T> entryClass) {
        String[] sortByProperties = getEntrySortByNames(entryClass);

        if (ArrayHelper.isEmpty(sortByProperties)) {
        	// Fall back to sortBy property name 
            sortByProperties = getEntrySortByProperties(entryClass);
            if (ArrayHelper.isEmpty(sortByProperties)) {
            	return null;
            }
        }

        OrderSpecifier[] sort = new OrderSpecifier[sortByProperties.length];
        for (int i = 0; i < sortByProperties.length; i++) {
            sort[i] = new OrderSpecifier(Order.ASC, Expressions.stringPath(sortByProperties[i]));
        }

        return sort;
    }

    @Override
    public List<AttributeData> exportEntry(String dn) {
        throw new EntryPersistenceException("This is deprectated method. Use exportEntry(String dn, Class<T> entryClass) instead of it!");
    }

	@Override
	public <T> List<AttributeData> exportEntry(String dn, String objectClass) {
		if (StringHelper.isEmpty(objectClass)) {
			throw new MappingException("Object class isn't defined!");
		}

		try {
            // Load entry
            ParsedKey keyWithInum = toSQLKey(dn);
            List<AttributeData> entry = getOperationService().lookup(keyWithInum.getKey(), objectClass);

            if (entry != null) {
                return entry;
            }
            
            return null;
        } catch (Exception ex) {
            throw new EntryPersistenceException(String.format("Failed to find entry: '%s'", dn), ex);
        }
	}

    private ConvertedExpression toSqlFilter(String key, String objectClass, Filter genericFilter, Map<String, PropertyAnnotation> propertiesAnnotationsMap) throws SearchException {
    	TableMapping tableMapping = getTableMapping(key, objectClass);

        return filterConverter.convertToSqlFilter(tableMapping, excludeObjectClassFilters(genericFilter), propertiesAnnotationsMap);
    }

    private ConvertedExpression toSqlFilterWithEmptyAlias(String key, String objectClass, Filter genericFilter, Map<String, PropertyAnnotation> propertiesAnnotationsMap) throws SearchException {
    	TableMapping tableMapping = getTableMapping(key, objectClass);

        return filterConverter.convertToSqlFilter(tableMapping, excludeObjectClassFilters(genericFilter), propertiesAnnotationsMap, true);
    }

	private TableMapping getTableMapping(String key, String objectClass) {
		TableMapping tableMapping = getOperationService().getTabeMapping(key, objectClass);
    	if (tableMapping == null) {
            throw new MappingException(String.format("Failed to get table mapping by key '%s' and objectClass '%s'", key, objectClass));
    	}

    	return tableMapping;
	}

    private ParsedKey toSQLKey(String dn) {
        return KEY_CONVERTER.convertToKey(dn);
    }

    @Override
	protected Filter addObjectClassFilter(Filter filter, String[] objectClasses) {
    	return filter;
/*
    	if (objectClasses.length == 0) {
			return filter;
		}
		
		// In SQL implementation we need to use first one as entry type
		Filter searchFilter = Filter.createEqualityFilter(OBJECT_CLASS, objectClasses[0]);
		if (filter != null) {
			searchFilter = Filter.createANDFilter(Filter.createANDFilter(searchFilter), filter);
		}

		return searchFilter;
*/
	}

    @Override
    public String encodeTime(String baseDN, Date date) {
        if (date == null) {
            return null;
        }

        SimpleDateFormat jsonDateFormat = new SimpleDateFormat(SqlOperationService.SQL_DATA_FORMAT);
        return jsonDateFormat.format(date);
    }

    @Override
	protected String encodeTime(Date date) {
		return encodeTime(null, date);
	}

    @Override
    public Date decodeTime(String date) {
		return decodeTime(null, date);
	}

    @Override
    public Date decodeTime(String baseDN, String date) {
    	return decodeTime(baseDN, date, false);
    }

    protected Date decodeTime(String baseDN, String date, boolean silent) {
        if (StringHelper.isEmpty(date)) {
            return null;
        }

        // Add ending Z if necessary
        String dateZ = date.endsWith("Z") ? date : date + "Z";
        try {
            return new Date(Instant.parse(dateZ).toEpochMilli());
        } catch (DateTimeParseException ex) {
        	if (!silent) {
	            LOG.error("Failed to decode generalized time '{}'", date, ex);
        	}

        	return null;
        }
    }

	@Override
	public boolean hasBranchesSupport(String dn) {
		return false;
	}

	@Override
	public boolean hasExpirationSupport(String primaryKey) {
		return false;
	}

	@Override
	public String getPersistenceType() {
		return SqlEntryManagerFactory.PERSISTENCE_TYPE;
	}

    @Override
	public String getPersistenceType(String primaryKey) {
		return SqlEntryManagerFactory.PERSISTENCE_TYPE;
	}

	@Override
	public PersistenceMetadata getPersistenceMetadata(String primaryKey) {
		return operationService.getPersistenceMetadata(primaryKey);
	}

	@Override
	public Map<String, Map<String, AttributeType>> getTableColumnsMap() {
		return Collections.unmodifiableMap(operationService.getTableColumnsMap());
	}

	@Override
	public PersistenceEntryManager getPersistenceEntryManager(String persistenceType) {
		if (SqlEntryManagerFactory.PERSISTENCE_TYPE.equals(persistenceType)) {
			return this;
		}
		
		return null;
	}

	@Override
	protected Object convertJsonToValue(Class<?> parameterType, Object propertyValue) {
		if (ReflectHelper.assignableFrom(parameterType, Map.class)  &&  propertyValue instanceof Map<?, ?>) {
			return propertyValue;
		}
    	return super.convertJsonToValue(parameterType, propertyValue);
	}

    @Override
	protected boolean hasMapSupport() {
		return true;
	}

    @Override
	protected Object getNativeDateAttributeValue(Date dateValue) {
		return dateValue;
    }

    @Override
    protected Object getNativeDateMultiAttributeValue(Date dateValue) {
        SimpleDateFormat jsonDateFormat = new SimpleDateFormat(JSON_DATA_FORMAT);
		return jsonDateFormat.format(dateValue);
	}

    @Override
	protected boolean isStoreFullEntry() {
		return true;
	}

	private String escapeValue(String value) {
		return ((SqlOperationService) operationService).escapeValue(value);
	}

	private void escapeValues(Object[] realValues) {
		((SqlOperationService) operationService).escapeValues(realValues);
	}

	private String unescapeValue(String value) {
		return ((SqlOperationService) operationService).unescapeValue(value);
	}

	private void unescapeValues(Object[] realValues) {
		((SqlOperationService) operationService).unescapeValues(realValues);
	}

	public String toInternalAttribute(String objectClass, String attributeName) {
		return ((SqlOperationService) operationService).toInternalAttribute(objectClass, attributeName);
	}

	public String[] toInternalAttributes(String objectClass, String[] attributeNames) {
		return ((SqlOperationService) operationService).toInternalAttributes(objectClass, attributeNames);
	}

	public String fromInternalAttribute(String objectClass, String internalAttributeName) {
		return ((SqlOperationService) operationService).fromInternalAttribute(objectClass, internalAttributeName);
	}

	public String[] fromInternalAttributes(String objectClass, String[] internalAttributeNames) {
		return ((SqlOperationService) operationService).fromInternalAttributes(objectClass, internalAttributeNames);
	}

	@Override
	public <T> AttributeType getAttributeType(String primaryKey, Class<T> entryClass, String propertyName) {
        // Check entry class
        checkEntryClass(entryClass, false);
        String[] objectClasses = getTypeObjectClasses(entryClass);

        SqlConnectionProvider sqlConnectionProvider = getOperationService().getConnectionProvider();
		TableMapping tableMapping = sqlConnectionProvider.getTableMappingByKey(primaryKey, getBaseObjectClass(objectClasses));

		Map<String, AttributeType> columTypes = tableMapping.getColumTypes();
		if (columTypes == null) {
			return null;
		}

		AttributeType attributeType = columTypes.get(propertyName.toLowerCase());
		
		return attributeType;
	}

	protected boolean isSupportForceUpdate() {
		return true;
	}

	private String getBaseObjectClassForDataOperation(String[] objectClasses) {
		if (ArrayHelper.isNotEmpty(objectClasses) && objectClasses.length > 1) {
			throw new MappingException("SQL ORM supports only one OC!");
		}
		
		return getBaseObjectClass(objectClasses);
	}

	private String getBaseObjectClass(String[] objectClasses) {
		if (ArrayHelper.isEmpty(objectClasses)) {
			throw new MappingException("Object class isn't defined!");
		}

		if (StringHelper.isEmpty(objectClasses[0])) {
			throw new MappingException("First object class is invalid!");
		}
		
		return objectClasses[0];
	}

	private String getBaseObjectClass(Class<?> entryClass, String[] objectClasses) {
		if (ArrayHelper.isEmpty(objectClasses)) {
			throw new MappingException(String.format("Object class isn't defined in bean '%s'!", entryClass));
		}
		
		return objectClasses[0];
	}

	@Override
	protected boolean isValidateAfterUpdate() {
		return validateAfterUpdate;
	}

}
