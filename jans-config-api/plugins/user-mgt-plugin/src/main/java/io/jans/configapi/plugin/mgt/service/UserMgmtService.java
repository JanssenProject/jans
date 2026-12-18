package io.jans.configapi.plugin.mgt.service;

import com.github.fge.jsonpatch.JsonPatchException;

import io.jans.model.GluuStatus;
import io.jans.model.attribute.AttributeValidation;
import io.jans.as.common.model.common.User;
import io.jans.as.common.util.AttributeConstants;
import io.jans.configapi.core.service.ConfigUserService;
import io.jans.as.model.config.StaticConfiguration;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.configapi.core.util.Jackson;
import io.jans.configapi.plugin.mgt.model.user.UserPatchRequest;
import io.jans.configapi.plugin.mgt.util.MgtUtil;
import io.jans.configapi.util.AuthUtil;
import io.jans.configapi.service.auth.AttributeService;
import io.jans.configapi.service.auth.ConfigurationService;
import io.jans.configapi.service.auth.DatabaseService;
import io.jans.model.JansAttribute;
import io.jans.model.SearchRequest;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.VersionMismatchException;
import io.jans.orm.model.AttributeType;
import io.jans.orm.model.PagedResult;
import io.jans.orm.model.SortOrder;
import io.jans.orm.model.base.CustomObjectAttribute;
import io.jans.orm.search.filter.Filter;
import io.jans.util.StringHelper;
import io.jans.util.exception.InvalidAttributeException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.commons.beanutils.BeanUtils;
import org.apache.commons.beanutils.BeanUtilsBean;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.jans.as.model.util.Util.escapeLog;

@ApplicationScoped
@Named("userMgmtSrv")
public class UserMgmtService {

    @Inject
    private Logger logger;

    @Inject
    private StaticConfiguration staticConfiguration;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    ConfigurationService configurationService;

    @Inject
    AttributeService attributeService;

    @Inject
    PersistenceEntryManager persistenceEntryManager;

    @Inject
    AuthUtil authUtil;

    @Inject
    MgtUtil mgtUtil;

    @Inject
    ConfigUserService userService;

    @Inject
    DatabaseService databaseService;

    private static final String BIRTH_DATE = "birthdate";
    private static final String MOBILE = "mobile";
    static final int MAX_UPDATE_ATTEMPTS = 5;

    /**
     * Obtain the base Distinguished Name (DN) under which people (user) entries are
     * stored.
     *
     * @return the base DN for people entries
     */
    public String getPeopleBaseDn() {
        return userService.getPeopleBaseDn();
    }

    /**
     * Builds and executes a paged user search based on the provided SearchRequest.
     *
     * Constructs substring OR-filters from assertion values across displayName,
     * description, mail, uid, givenName, middleName, nickname, sn, inum and mobile
     * (mobile is treated as a multi-valued attribute), and combines them with
     * per-field filters from the request's fieldValueMap (fields typed as `jsonb`
     * and the mobile field are treated as multi-valued). The search is executed
     * under the people base DN using the requested sorting and pagination. Inactive
     * custom attributes are removed from resulting users before returning.
     *
     * @param searchRequest the search parameters including assertion values,
     *                      field-value map, sorting and pagination
     * @return a paged result of User objects whose custom attributes have been
     *         filtered to exclude inactive attributes
     */
    public PagedResult<User> searchUsers(SearchRequest searchRequest) {
        return searchUsers(searchRequest, null);
    }

    /**
     * Search users, optionally limited to the single entry identified by
     * {@code restrictToInum}.
     *
     * @param searchRequest  the search parameters
     * @param restrictToInum when not blank, only the user with this inum can match
     * @return a paged result of matching users
     */
    public PagedResult<User> searchUsers(SearchRequest searchRequest, String restrictToInum) {
        if (logger.isInfoEnabled()) {
            logger.info("Search Users with searchRequest:{}, getPeopleBaseDn():{}", escapeLog(searchRequest),
                    getPeopleBaseDn());
        }

        // Persistence backends treat a zero count as unlimited, so fetch one entry to
        // get the total and drop it.
        boolean countOnly = searchRequest.getCount() != null && searchRequest.getCount() <= 0;

        boolean useLowercaseFilter = configurationService.isLowercaseFilter(userService.getPeopleBaseDn());
        logger.info("For searching user user useLowercaseFilter?:{}", useLowercaseFilter);

        Filter displayNameFilter, descriptionFilter, mailFilter, uidFilter, inumFilter, givenNameFilter,
                middleNameFilter, nicknameFilter, snFilter, mobileFilter, searchFilter = null;
        List<Filter> filters = new ArrayList<>();
        if (searchRequest.getFilterAssertionValue() != null && !searchRequest.getFilterAssertionValue().isEmpty()) {

            for (String assertionValue : searchRequest.getFilterAssertionValue()) {
                logger.info("For searching user - assertionValue:{}", assertionValue);
                assertionValue = StringHelper.toLowerCase(assertionValue);
                String[] targetArray = new String[] { assertionValue };
                logger.info("For searching user - targetArray?:{}", targetArray);

                displayNameFilter = Filter.createSubstringFilter(AttributeConstants.DISPLAY_NAME, null, targetArray,
                        null);
                descriptionFilter = Filter.createSubstringFilter(AttributeConstants.DESCRIPTION, null, targetArray,
                        null);
                mailFilter = Filter.createSubstringFilter(AttributeConstants.MAIL, null, targetArray, null);
                givenNameFilter = Filter.createSubstringFilter("givenName", null, targetArray, null);
                middleNameFilter = Filter.createSubstringFilter("middleName", null, targetArray, null);
                nicknameFilter = Filter.createSubstringFilter("nickname", null, targetArray, null);
                snFilter = Filter.createSubstringFilter("sn", null, targetArray, null);
                uidFilter = Filter.createSubstringFilter("uid", null, targetArray, null);
                mobileFilter = Filter.createSubstringFilter(MOBILE, null, targetArray, null).multiValued(3);

                inumFilter = Filter.createSubstringFilter(AttributeConstants.INUM, null, targetArray, null);
                filters.add(Filter.createORFilter(displayNameFilter, descriptionFilter, mailFilter, uidFilter,
                        givenNameFilter, middleNameFilter, nicknameFilter, snFilter, inumFilter, mobileFilter));
            }
            searchFilter = Filter.createORFilter(filters);
        }

        logger.debug("User pattern searchFilter:{}, searchRequest.getFieldValueMap():{}", searchFilter,
                searchRequest.getFieldValueMap());

        List<Filter> fieldValueFilters = getFieldValueFilters(searchRequest);
        logger.debug("User pattern fieldValueFilters:{}", fieldValueFilters);
        if (fieldValueFilters.isEmpty()) {
            searchFilter = Filter.createANDFilter(Filter.createORFilter(filters),
                    Filter.createANDFilter(fieldValueFilters));
        }
        if (StringUtils.isNotBlank(restrictToInum)) {
            Filter inumEqualityFilter = Filter.createEqualityFilter(AttributeConstants.INUM, restrictToInum);
            searchFilter = searchFilter == null ? inumEqualityFilter
                    : Filter.createANDFilter(searchFilter, inumEqualityFilter);
        }

        logger.info("Users searchFilter:{}", searchFilter);
        PagedResult<User> pagedResult = persistenceEntryManager.findPagedEntries(userService.getPeopleBaseDn(),
                User.class, searchFilter, null, searchRequest.getSortBy(),
                SortOrder.getByValue(searchRequest.getSortOrder()), searchRequest.getStartIndex(),
                countOnly ? 1 : searchRequest.getCount(), searchRequest.getMaxCount());

        if (countOnly) {
            pagedResult.setEntries(new ArrayList<>());
            pagedResult.setEntriesCount(0);
            return pagedResult;
        }

        // remove inactive claims
        List<User> users = this.verifyCustomAttributes(pagedResult.getEntries());
        pagedResult.setEntries(users);
        return pagedResult;
    }

    /**
     * Retrieve users matching the specified uid that are marked active.
     *
     * @param name the uid (login name) to search for
     * @return the list of matching active User objects, or `null` if an error
     *         occurs
     */
    public List<User> getUserByName(String name) {
        logger.info("Get user by name:{} ", name);
        List<User> users = null;
        try {
            Filter nameFilter = Filter.createANDFilter(Filter.createEqualityFilter("uid", name),
                    Filter.createEqualityFilter("jansStatus", GluuStatus.ACTIVE.getValue()));

            logger.debug("Get user by nameFilter:{} ", nameFilter);
            users = persistenceEntryManager.findEntries(userService.getPeopleBaseDn(), User.class, nameFilter);
            logger.debug("Asset by name:{} are users:{}", name, users);

        } catch (Exception ex) {
            logger.error("Failed to load user with name:{}, ex:{}", name, ex);
        }
        return users;
    }

    public List<User> getUserByEmail(String email) {
        logger.info("Get user by email:{} ", email);
        List<User> users = null;
        try {
            Filter emailFilter = Filter.createANDFilter(Filter.createEqualityFilter("mail", email),
                    Filter.createEqualityFilter("jansStatus", GluuStatus.ACTIVE.getValue()));

            logger.debug("Get user by emailFilter:{} ", emailFilter);
            users = persistenceEntryManager.findEntries(userService.getPeopleBaseDn(), User.class, emailFilter);
            logger.debug("Asset by email:{} are users:{}", email, users);

        } catch (Exception ex) {
            logger.error("Failed to load user with email:{}, ex:{}", email, ex);
        }
        return users;
    }

    public void removeUser(User user) {
        persistenceEntryManager.removeRecursively(user.getDn(), User.class);
    }

    public User patchUser(String inum, UserPatchRequest userPatchRequest) throws JsonPatchException, IOException {
        return patchUser(inum, userPatchRequest, true);
    }

    public User patchUser(String inum, UserPatchRequest userPatchRequest, boolean allowRoleChange)
            throws JsonPatchException, IOException {
        if (logger.isInfoEnabled()) {
            logger.info("Details to patch user  inum:{}, UserPatchRequest:{} ", escapeLog(inum),
                    escapeLog(userPatchRequest));
        }
        if (StringHelper.isEmpty(inum)) {
            return null;
        }

        boolean setsStatus = patchSetsStatus(userPatchRequest);
        GluuStatus readStatus = null;
        VersionMismatchException conflict = null;
        for (int attempt = 1;; attempt++) {
            User user = userService.getUserByInum(inum);
            if (user == null) {
                return null;
            }
            if (conflict == null) {
                readStatus = user.getStatus();
            } else if (setsStatus && user.getStatus() != readStatus) {
                // the requested status was chosen against the first read; don't let it override a newer one
                throw conflict;
            }
            user = applyPatch(user, userPatchRequest, allowRoleChange);
            try {
                return saveWithVersion(user);
            } catch (VersionMismatchException ex) {
                checkRetry(user, attempt, ex);
                conflict = ex;
            }
        }
    }

    private boolean patchSetsStatus(UserPatchRequest userPatchRequest) {
        if (StringUtils.isNotEmpty(userPatchRequest.getJsonPatchString())
                && Jackson.isFieldPresent(userPatchRequest.getJsonPatchString(), "status")) {
            return true;
        }
        List<CustomObjectAttribute> customAttributes = userPatchRequest.getCustomAttributes();
        return customAttributes != null && customAttributes.stream()
                .anyMatch(attribute -> attribute != null && AttributeConstants.JANS_STATUS.equalsIgnoreCase(attribute.getName()));
    }

    private User applyPatch(User user, UserPatchRequest userPatchRequest, boolean allowRoleChange)
            throws JsonPatchException, IOException {
        logger.debug("User to be patched- user:{}", user);
        Set<String> rolesBeforePatch = getAdminUIRoles(user);
        final String dnBeforePatch = user.getDn();
        final String inumBeforePatch = user.getAttribute("inum");
        // version is @JsonIgnore, so the JSON patch round trip drops it; also stops a patch from setting it
        final Long versionRead = user.getVersion();
        // apply direct patch for basic attributes
        if (StringUtils.isNotEmpty(userPatchRequest.getJsonPatchString())) {
            logger.debug("Patch basic attributes");
            user = Jackson.applyPatch(userPatchRequest.getJsonPatchString(), user);
            logger.debug("User after patching basic attributes - user:{}", user);
        }
        user.setVersion(versionRead);

        // patch for customAttributes
        if (userPatchRequest.getCustomAttributes() != null && !userPatchRequest.getCustomAttributes().isEmpty()) {
            logger.debug("Patch Custom Attributes");
            updateCustomAttributes(user, userPatchRequest.getCustomAttributes());
        }

        logger.debug("User before patch user:{}", user);

        // patch must not retarget the write to another entry
        if (!Strings.CI.equals(dnBeforePatch, user.getDn())
                || !Strings.CI.equals(inumBeforePatch, user.getAttribute("inum"))) {
            throw new InvalidAttributeException("Changing 'dn' or 'inum' is not allowed");
        }

        if (!allowRoleChange && !rolesBeforePatch.equals(getAdminUIRoles(user))) {
            throw new InvalidAttributeException("Not authorized to change '" + getRoleAttributeName() + "'");
        }

        // persist user
        ignoreCustomObjectClassesForNonLDAP(user);
        user = userService.updateUser(user);

        // remove inactive claims
        if (user != null) {
            List<User> users = new ArrayList<>();
            users.add(user);
            users = this.verifyCustomAttributes(users);
            user = users.get(0);
        }

        logger.info("User after patch user:{}", user);
        return user;

    }

    public Set<String> getAdminUIRoles(User user) {
        Set<String> roles = new HashSet<>();
        if (user == null || user.getCustomAttributes() == null) {
            return roles;
        }
        for (CustomObjectAttribute attribute : user.getCustomAttributes()) {
            if (attribute != null && getRoleAttributeName().equalsIgnoreCase(attribute.getName())
                    && attribute.getValues() != null) {
                attribute.getValues().stream().filter(Objects::nonNull).map(String::valueOf).forEach(roles::add);
            }
        }
        return roles;
    }

    public User getUserBasedOnInum(String inum) {
        User result = null;
        try {
            result = userService.getUserByInum(inum);

            // remove inactive claims
            if (result != null) {
                List<User> users = new ArrayList<>();
                users.add(result);
                users = this.verifyCustomAttributes(users);
                result = users.get(0);
            }

        } catch (Exception ex) {
            logger.error("Failed to load user entry", ex);
        }
        return result;
    }

    public List<User> excludeAttributes(List<User> users, String commaSeparatedString)
            throws IllegalAccessException, InvocationTargetException {
        logger.debug("Attributes:{} to be excluded from users:{} ", commaSeparatedString, users);

        if (users == null || users.isEmpty() || StringUtils.isEmpty(commaSeparatedString)) {
            return users;
        }

        for (User user : users) {
            excludeAttributes(user, commaSeparatedString);
        }
        logger.info("Users:{} after excluding attribute:{} ", users, commaSeparatedString);

        return users;
    }

    public User excludeAttributes(User user, String commaSeparatedString)
            throws IllegalAccessException, InvocationTargetException {
        logger.debug("Attributes:{} to be excluded from user:{} ", commaSeparatedString, user);

        if (user == null || StringUtils.isEmpty(commaSeparatedString)) {
            return user;
        }

        List<String> excludedAttributes = Arrays.asList(commaSeparatedString.split(","));
        logger.debug("Attributes List:{} to be excluded ", excludedAttributes);

        List<Field> allFields = authUtil.getAllFields(user.getClass());
        logger.debug("All user fields :{} ", allFields);

        HashMap<String, String> map = new HashMap<>();
        for (String attribute : excludedAttributes) {
            logger.debug("User class allFields:{} conatins attribute:{} ? :{} ", allFields, attribute,
                    authUtil.containsField(allFields, attribute));
            if (authUtil.containsField(allFields, attribute)) {
                logger.debug("User class contains attribute:{} ! ", attribute);
                map.put(attribute, null);
            } else {
                logger.debug("Removing custom attribute:{} from user:{} ", attribute, user);
                user.removeAttribute(attribute);
            }
        }

        logger.info("Attributes map:{} to be excluded ", map);
        if (!map.isEmpty()) {
            logger.debug("Removing simple attributes:{} from user object ", map);
            BeanUtilsBean.getInstance().getConvertUtils().register(false, false, 0);
            BeanUtils.populate(user, map);
        }

        return user;
    }

    public String getUserExclusionAttributesAsString() {
        return authUtil.getUserExclusionAttributesAsString();
    }

    public String checkMandatoryFields(User user, List<String> excludeAttributes)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        List<String> mandatoryAttributes = authUtil.getUserMandatoryAttributes();
        logger.debug("mandatoryAttributess :{}, excludeAttributes:{} ", mandatoryAttributes, excludeAttributes);

        List<String> requiredAttributes = getJansAttributeName(this.getRequiredAttributes());
        logger.debug("requiredAttributes:{} ", requiredAttributes);

        if (requiredAttributes != null && !requiredAttributes.isEmpty()) {
            if (mandatoryAttributes == null) {
                mandatoryAttributes = new ArrayList<>();
            }
            mandatoryAttributes.addAll(requiredAttributes);
        }
        logger.info("Final mandatoryAttributes after adding requiredAttributes is {} ", mandatoryAttributes);

        StringBuilder missingAttributes = new StringBuilder();

        if (mandatoryAttributes == null || mandatoryAttributes.isEmpty()) {
            return missingAttributes.toString();
        }

        List<Field> allFields = authUtil.getAllFields(user.getClass());
        logger.debug("All user fields :{} ", allFields);

        Object attributeValue = null;
        for (String attribute : mandatoryAttributes) {
            logger.debug("User class allFields:{} conatins attribute:{} ? :{} ", allFields, attribute,
                    authUtil.containsField(allFields, attribute));

            // check if to be excluded
            if (isExcludedAttribute(excludeAttributes, attribute)) {
                logger.debug("Not checking if the attribute:{} is missing as it's in excludeAttributes:{}", attribute,
                        excludeAttributes);
                continue;
            }

            if (authUtil.containsField(allFields, attribute)) {
                logger.debug("Checking if attribute:{} is simple attribute", attribute);
                attributeValue = BeanUtils.getProperty(user, attribute);
                logger.debug("User basic attribute:{} - attributeValue:{} ", attribute, attributeValue);
            } else {
                logger.debug("Checking if attribute:{} is custom attribute", attribute);
                attributeValue = user.getAttribute(attribute);
                logger.debug("User custom attribute:{} - attributeValue:{} ", attribute, attributeValue);
            }

            if (attributeValue == null) {
                missingAttributes.append(attribute).append(",");
            }
        }
        logger.debug("Checking mandatory missingAttributes:{} ", missingAttributes);
        if (missingAttributes.length() > 0) {
            missingAttributes.replace(missingAttributes.lastIndexOf(","), missingAttributes.length(), "");
        }

        logger.info("Returning missingAttributes:{} ", missingAttributes);
        return missingAttributes.toString();
    }

    public User parseBirthDateAttribute(User user) {
        logger.info("user:{}", user);
        if (user != null && user.getAttributeObjectValues(BIRTH_DATE) != null) {
            logger.info("user.getAttributeObjectValues(BIRTH_DATE):{}", user.getAttributeObjectValues(BIRTH_DATE));
            Optional<Object> optionalBithdate = user.getAttributeObjectValues(BIRTH_DATE).stream().findFirst();

            if (!optionalBithdate.isPresent()) {
                return user;
            }

            Date date = mgtUtil.parseStringToDateObj(optionalBithdate.get().toString());
            // parse date with persistenceEntryManager.decodeTime if it is null
            if (date == null) {
                date = persistenceEntryManager.decodeTime(null, optionalBithdate.get().toString());
            }
            logger.info("date:{}, user.getAttributeObjectValues(BIRTH_DATE):{}", date,
                    user.getAttributeObjectValues(BIRTH_DATE));
            user.getCustomAttributes().remove(new CustomObjectAttribute(BIRTH_DATE));
            user.getCustomAttributes().add(new CustomObjectAttribute(BIRTH_DATE, date));
        }
        return user;
    }

    public User ignoreCustomObjectClassesForNonLDAP(User user) {
        String persistenceType = configurationService.getPersistenceType();
        logger.debug("persistenceType: {}, isLDAP?:{}, user.getCustomObjectClasses():{}", persistenceType, isLDAP(),
                user.getCustomObjectClasses());

        if (!isLDAP()) {
            logger.info(
                    "Setting CustomObjectClasses :{} to null as its used only for LDAP and current persistenceType is {} ",
                    user.getCustomObjectClasses(), persistenceType);
            user.setCustomObjectClasses(null);
        }
        logger.debug("Final user.getCustomObjectClasses():{} ", user.getCustomObjectClasses());
        return user;
    }

    public boolean isLDAP() {
        boolean isLDAP = false;
        String persistenceType = getPersistenceType();
        logger.debug("persistenceType: {}", persistenceType);
        if (PersistenceEntryManager.PERSITENCE_TYPES.ldap.name().equals(persistenceType)) {
            isLDAP = true;
        }
        return isLDAP;
    }

    public String getPersistenceType() {
        return configurationService.getPersistenceType();
    }

    public User addUser(User user, boolean active) {
        logger.info("\n Creating user:{}, active:{}", user, active);
        user = userService.addUser(user, active);
        logger.info("New user:{}\n", user);
        // remove inactive claims
        if (user != null) {
            List<User> users = new ArrayList<>();
            users.add(user);
            users = this.verifyCustomAttributes(users);
            if (users != null && !users.isEmpty()) {
                user = users.get(0);
            }
        }
        return user;
    }

    public User updateUser(User user) {
        return updateUser(user, userService.getUserByDn(user.getDn()), true, user.getStatus() == null);
    }

    /**
     * Replace the stored user with {@code user}, conditional on the version of {@code read}, the
     * caller's read of the entry. {@code keepStoredStatus} writes the stored status instead of the
     * one on {@code user}. On a concurrent write the entry is re-read and the write retried on its
     * version, unless the request sets a status and the stored status changed since {@code read}:
     * that conflict is thrown.
     */
    public User updateUser(User user, User read, boolean allowRoleChange, boolean keepStoredStatus) {
        logger.info("\n Updating user:{}", user);
        if (read == null) {
            return null;
        }
        User base = read;
        for (int attempt = 1;; attempt++) {
            user.setVersion(base.getVersion());
            if (keepStoredStatus) {
                user.setStatus(base.getStatus());
            }
            if (!allowRoleChange && !getAdminUIRoles(base).equals(getAdminUIRoles(user))) {
                throw new InvalidAttributeException("Not authorized to change '" + getRoleAttributeName() + "'");
            }
            try {
                return saveWithVersion(user);
            } catch (VersionMismatchException ex) {
                base = reReadForRetry(user, read, keepStoredStatus, attempt, ex);
                if (base == null) {
                    return null;
                }
            }
        }
    }

    private User reReadForRetry(User user, User read, boolean keepStoredStatus, int attempt,
            VersionMismatchException ex) {
        checkRetry(user, attempt, ex);
        User current = userService.getUserByDn(user.getDn());
        // the requested status was chosen against the read; don't let it override a newer one
        if (current != null && !keepStoredStatus && current.getStatus() != read.getStatus()) {
            throw ex;
        }
        return current;
    }

    private User saveWithVersion(User user) {
        user.setUpdatedAt(new Date());
        try {
            persistenceEntryManager.updateWithVersion(user);
        } catch (io.jans.orm.exception.UnsupportedOperationException ex) {
            logger.debug("Versioned update not supported, falling back to merge: {}", ex.getMessage());
            persistenceEntryManager.merge(user);
        }
        User updated = userService.getUserByDn(user.getDn());
        logger.info("Updated user:{} \n", updated);
        // remove inactive claims
        if (updated != null) {
            removeInActiveCustomAttribute(updated.getCustomAttributes());
        }
        return updated;
    }

    private void checkRetry(User user, int attempt, VersionMismatchException ex) {
        if (attempt >= MAX_UPDATE_ATTEMPTS) {
            logger.warn("User:{} still changing after {} update attempts", user.getDn(), attempt);
            throw ex;
        }
        logger.debug("User:{} changed since read (attempt {}), retrying", user.getDn(), attempt);
    }

    public List<User> verifyCustomAttributes(List<User> users) {
        logger.info("Verify CustomAttributes for users: {}", users);
        if (users == null || users.isEmpty()) {
            return users;
        }
        for (User user : users) {
            List<CustomObjectAttribute> customAttributes = user.getCustomAttributes();
            // remove inactive attributes
            removeInActiveCustomAttribute(customAttributes);
        }
        return users;
    }

    public List<CustomObjectAttribute> removeInActiveCustomAttribute(List<CustomObjectAttribute> customAttributes) {

        if (customAttributes == null || customAttributes.isEmpty()) {
            return customAttributes;
        }

        // remove attribute that are not active
        for (Iterator<CustomObjectAttribute> it = customAttributes.iterator(); it.hasNext();) {
            CustomObjectAttribute attr = it.next();
            String attributeName = attr.getName();
            logger.debug("Verify status of attributeName: {}, attr.getValue():{}, attr.getValues():{}", attributeName,
                    attr.getValue(), attr.getValues());
            List<JansAttribute> attList = findAttributeByName(attributeName);
            logger.info("attributeName:{} data is attList: {}", attributeName, attList);

            if (CollectionUtils.isNotEmpty(attList)
                    && !GluuStatus.ACTIVE.getValue().equalsIgnoreCase(attList.get(0).getStatus().getValue())) {
                logger.info("\n\n*** Removing attribute as it is not active attributeName: {} , status:{} ***\n",
                        attributeName, attList.get(0).getStatus().getValue());
                it.remove();
            }
        }
        return customAttributes;
    }

    public List<JansAttribute> findAttributeByName(String name) {
        return persistenceEntryManager.findEntries(getDnForAttribute(null), JansAttribute.class,
                Filter.createEqualityFilter(AttributeConstants.JANS_ATTR_NAME, name));
    }

    public List<JansAttribute> getRequiredAttributes() {
        List<JansAttribute> jansAttributes = null;
        try {
            Filter requiredFilter = Filter.createANDFilter(Filter.createEqualityFilter("jansRequired", true),
                    Filter.createEqualityFilter(AttributeConstants.JANS_STATUS, "active"));

            logger.info("requiredFilter:{}", requiredFilter);
            jansAttributes = persistenceEntryManager.findEntries(getDnForAttribute(null), JansAttribute.class,
                    requiredFilter);
            logger.info("Required JansAttribute jansAttributes:{}", jansAttributes);

        } catch (Exception ex) {
            logger.error("Failed to load required attribute", ex);
        }
        return jansAttributes;
    }

    public List<String> getJansAttributeName(List<JansAttribute> jansAttributeList) {
        List<String> jansAttributeNameList = null;

        if (jansAttributeList == null || jansAttributeList.isEmpty()) {
            return jansAttributeNameList;
        }

        jansAttributeNameList = new ArrayList<>();

        for (JansAttribute attribute : jansAttributeList) {
            jansAttributeNameList.add(attribute.getName());
        }
        return jansAttributeNameList;
    }

    public void validateAttributes(List<CustomObjectAttribute> customAttributes) {
        if (customAttributes == null || customAttributes.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (CustomObjectAttribute customObjectAttribute : customAttributes) {
            logger.info("customObjectAttribute.getName():{}", customObjectAttribute.getName());
            JansAttribute attribute = attributeService.getAttributeByName(customObjectAttribute.getName());
            AttributeValidation validation = null;
            if (attribute != null) {
                validation = attribute.getAttributeValidation();
            }
            logger.info("customObjectAttribute.getName():{}, validation:{}", customObjectAttribute.getName(),
                    validation);
            if (validation != null) {
                String errorMsg = validateCustomAttributes(customObjectAttribute, validation);
                logger.info("customObjectAttribute.getName():{}, errorMsg:{}", customObjectAttribute.getName(),
                        errorMsg);
                if (StringUtils.isNotBlank(errorMsg)) {
                    sb.append(errorMsg);
                }
            }
        }

        if (StringUtils.isNotBlank(sb.toString())) {
            logger.error("Attribute validation failed with error msg:{} \n", sb);
            throw new InvalidAttributeException(sb.toString());
        }

    }

    public String getAttributeType(String attributeName) {
        logger.info(" Validate attributeName:{}, getPersistenceType():{}, appConfiguration:{}", attributeName,
                getPersistenceType(), appConfiguration);
        String type = null;
        try {

            logger.info(
                    "attributeName:{}, persistenceEntryManager.getAttributeType(ou=people,o=jans, User.class,attributeName)():{}",
                    attributeName,
                    persistenceEntryManager.getAttributeType("ou=people,o=jans", User.class, attributeName));
            AttributeType attributeType = persistenceEntryManager.getAttributeType("ou=people,o=jans", User.class,
                    attributeName);
            logger.info("\n attributeName:{}, attributeType():{}", attributeName, attributeType);

            if (attributeType != null) {
                type = attributeType.getType();
            }
        } catch (Exception ex) {
            throw new InvalidAttributeException("(" + attributeName + ") is invalid");
        }
        return type;
    }

    /* Helper methods */

    private String getDnForAttribute(String inum) {
        String attributesDn = staticConfiguration.getBaseDn().getAttributes();
        if (StringHelper.isEmpty(inum)) {
            return attributesDn;
        }
        return String.format("inum=%s,%s", inum, attributesDn);
    }

    private boolean isExcludedAttribute(List<String> excludeAttributes, String attribute) {
        logger.debug(" Is attribute:{} in excludeAttributeList:{} ", attribute, excludeAttributes);

        if (excludeAttributes == null || excludeAttributes.isEmpty()) {
            return false;
        }

        return excludeAttributes.stream().anyMatch(e -> e.equals(attribute));
    }

    private String validateCustomAttributes(CustomObjectAttribute customObjectAttribute,
            AttributeValidation attributeValidation) {
        logger.info("Validate attributeValidation:{}", attributeValidation);

        StringBuilder sb = new StringBuilder();
        if (customObjectAttribute == null || attributeValidation == null) {
            return sb.toString();
        }

        String attributeName = customObjectAttribute.getName();
        try {
            String attributeValue = String.valueOf(customObjectAttribute.getValue());
            if (StringUtils.isBlank(attributeValue)) {
                return sb.toString();

            }
            Integer minvalue = attributeValidation.getMinLength();
            Integer maxValue = attributeValidation.getMaxLength();
            String regexpValue = attributeValidation.getRegexp();
            logger.info(
                    "Validate attributeValue.length():{}, attributeValidation.getMinLength():{}, attributeValidation.getMaxLength():{}, attributeValidation.getRegexp():{}",
                    attributeValue.length(), attributeValidation.getMinLength(), attributeValidation.getMaxLength(),
                    attributeValidation.getRegexp());

            // minvalue Validation
            if (minvalue != null && attributeValue.length() < minvalue) {
                sb.append(",must be at least " + minvalue + " characters");
            }

            // maxValue Validation
            if (maxValue != null && attributeValue.length() > maxValue) {
                sb.append(",must be less than " + maxValue + " characters");
            }

            // regexpValue; skipped for values already rejected so oversized input never
            // reaches the regex engine
            if (sb.length() == 0 && StringUtils.isNotBlank(regexpValue)) {
                Pattern pattern = Pattern.compile(regexpValue);
                Matcher matcher = pattern.matcher(attributeValue);
                if (!matcher.matches()) {
                    sb.append(",must match (" + regexpValue + ") pattern");
                }
            }
        } catch (Exception ex) {
            logger.error("Error while validating attributeName:{}", attributeName);
        }
        logger.info("Validate reuslt for attributeName:{} is sb :{} ", attributeName, sb);

        if (StringUtils.isNotBlank(sb.toString())) {
            sb.insert(0, "'" + attributeName + "' -> ");
            sb.append("  ");
        }
        return sb.toString();
    }

    private User updateCustomAttributes(User user, List<CustomObjectAttribute> customAttributes) {
        logger.info("Custom Attributes to update for - user:{} ", user);

        if (customAttributes == null || customAttributes.isEmpty()) {
            return user;
        }
        // validate custom attribute validation
        validateAttributes(customAttributes);

        StringBuilder attributeAdded = new StringBuilder();
        StringBuilder attributeEdited = new StringBuilder();
        StringBuilder attributeDeleted = new StringBuilder();

        for (CustomObjectAttribute attribute : customAttributes) {
            CustomObjectAttribute existingAttribute = userService.getCustomAttribute(user, attribute.getName());
            logger.debug("Existing CustomAttributes with existingAttribute:{} ", existingAttribute);

            // add
            if (existingAttribute == null) {
                boolean result = userService.addUserAttribute(user, attribute.getName(), attribute.getValues(),
                        attribute.isMultiValued());
                attributeAdded.append(attribute.getName()).append(",");
                logger.debug("Result of adding CustomAttributes attribute.getName():{} , result:{} ",
                        attribute.getName(), result);
            }
            // remove attribute
            else if (attribute.getValue() == null || attribute.getValues() == null) {
                user.removeAttribute(attribute.getName());
                attributeDeleted.append(attribute.getName()).append(",");
            }
            // replace attribute
            else {
                existingAttribute.setMultiValued(attribute.isMultiValued());
                existingAttribute.setValues(attribute.getValues());
                attributeEdited.append(attribute.getName()).append(",");
            }
        }

        logger.info(" *** Attribute added - {} {}", attributeAdded, "***");
        logger.info(" *** Attribute edited - {} {}", attributeEdited, "***");
        logger.info(" *** Attribute removed - {} {}", attributeDeleted, "***");
        return user;
    }

    private List<Filter> getFieldValueFilters(SearchRequest searchRequest) {
        if (logger.isInfoEnabled()) {
            logger.info("Search Users FieldValueFilters with searchRequest:{}", escapeLog(searchRequest));
        }

        List<Filter> fieldValueFilters = new ArrayList<>();
        if (searchRequest.getFieldValueMap() != null && !searchRequest.getFieldValueMap().isEmpty()) {
            for (Map.Entry<String, String> entry : searchRequest.getFieldValueMap().entrySet()) {

                logger.debug("User entry.getKey():{}, entry.getValue():{}", entry.getKey(), entry.getValue());
                String[] valueArr = new String[] { entry.getValue() };
                String attributeType = this.getAttributeType(entry.getKey());
                logger.trace("User field entry.getKey():{}, attributeType:{}", entry.getKey(), attributeType);
                Filter dataFilter = Filter.createSubstringFilter(entry.getKey(), null, valueArr, null);
                if ((entry.getKey() != null && entry.getKey().equalsIgnoreCase(MOBILE))
                        || (attributeType != null && attributeType.equalsIgnoreCase("jsonb"))) {
                    dataFilter = Filter.createSubstringFilter(entry.getKey(), null, valueArr, null).multiValued(3);
                }

                logger.debug("User dataFilter:{}", dataFilter);
                fieldValueFilters.add(Filter.createANDFilter(dataFilter));
            }
        }

        return fieldValueFilters;
    }
    
    public String getRoleAttributeName() {
        return this.authUtil.getRoleAttributeName();
    }

}