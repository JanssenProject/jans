package io.jans.configapi.plugin.mgt.rest;

import com.github.fge.jsonpatch.JsonPatchException;
import io.jans.as.common.model.common.User;

import io.jans.configapi.core.model.ApiError;
import io.jans.configapi.core.model.exception.ApiApplicationException;
import io.jans.configapi.core.util.ApiErrorResponse;
import io.jans.configapi.core.rest.BaseResource;
import io.jans.configapi.core.rest.ProtectedApi;
import io.jans.configapi.plugin.mgt.model.user.CustomUser;
import io.jans.configapi.plugin.mgt.model.user.UserPatchRequest;
import io.jans.configapi.plugin.mgt.service.UserMgmtService;
import io.jans.configapi.plugin.mgt.util.Constants;
import io.jans.configapi.plugin.mgt.util.MgtUtil;
import io.jans.configapi.util.ApiAccessConstants;
import io.jans.configapi.util.ApiConstants;
import io.jans.configapi.util.AuthUtil;
import io.jans.model.GluuStatus;
import io.jans.model.SearchRequest;
import io.jans.orm.exception.VersionMismatchException;
import io.jans.orm.model.PagedResult;
import io.jans.util.StringHelper;
import io.jans.util.exception.InvalidAttributeException;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.slf4j.Logger;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.*;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.jans.as.model.util.Util.escapeLog;

import org.apache.commons.lang3.StringUtils;

@Path(Constants.CONFIG_USER)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@ApplicationScoped
public class UserResource extends BaseResource {

    private static final String USER = "user";
    private static final String MAIL = "mail";
    private static final String DISPLAY_NAME = "displayName";
    private static final String GIVEN_NAME = "givenName";
    private static final String USER_PWD = "userPassword";
    private static final String INUM = "inum";
    private static final String USER_PLACEHOLDER = "user:{}";
    private static final String USER_UPDATE_FLAG_PLACEHOLDER = "user:{}, isUpdate:{}";
    private static final Pattern SEARCH_ATTRIBUTE_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]*$");
    private static final String LOGGED_IN_USER = "Logged-in user{";
    private static final StringBuilder USER_PERMISSION_ERROR_MSG = new StringBuilder("%s User")
            .append(" does not have super admin permission to fetch/modify user{%s}");

    private class UserPagedResult extends PagedResult<CustomUser> {
    };

    @Inject
    Logger logger;

    @Inject
    MgtUtil mgtUtil;

    @Inject
    AuthUtil authUtil;

    @Inject
    UserMgmtService userMgmtSrv;

    /**
     * Retrieves a paged list of users matching the provided search, filter, and
     * sort parameters.
     *
     * @param limit          maximum number of results to return
     * @param pattern        search pattern to match user entries
     * @param startIndex     1-based index of the first result to return
     * @param sortBy         attribute used to order the returned results
     * @param sortOrder      sort direction; allowed values are "ascending" and
     *                       "descending"
     * @param fieldValuePair comma-separated field=value filters (e.g.,
     *                       "mail=abc@mail.com,jansStatus=true")
     * @return a paged result containing matching CustomUser entries and paging
     *         metadata
     * @throws IllegalAccessException    if an error occurs accessing properties
     *                                   during conversion
     * @throws InvocationTargetException if an invoked method or constructor during
     *                                   conversion throws an exception
     */
    @Operation(summary = "Gets list of users", description = "Gets list of users", operationId = "get-user", tags = {
            "Configuration – User Management" }, security = {
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_READ_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_WRITE_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_ADMIN_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.SUPER_ADMIN_READ_ACCESS }) })
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = UserPagedResult.class), examples = @ExampleObject(name = "Response json example", value = "example/user/user-all.json"))),
            @ApiResponse(responseCode = "401", description = "Unauthorized"),
            @ApiResponse(responseCode = "500", description = "InternalServerError") })
    @GET
    @ProtectedApi(scopes = { ApiAccessConstants.USER_READ_ACCESS }, groupScopes = {
            ApiAccessConstants.USER_WRITE_ACCESS }, superScopes = { ApiAccessConstants.USER_ADMIN_ACCESS,
                    ApiAccessConstants.SUPER_ADMIN_READ_ACCESS })
    public Response getUsers(@Context HttpServletRequest servletRequest,
            @Parameter(description = "Search size - max size of the results to return") @DefaultValue(ApiConstants.DEFAULT_LIST_SIZE) @QueryParam(value = ApiConstants.LIMIT) int limit,
            @Parameter(description = "Search pattern") @DefaultValue("") @QueryParam(value = ApiConstants.PATTERN) String pattern,
            @Parameter(description = "The 1-based index of the first query result") @DefaultValue(ApiConstants.DEFAULT_LIST_START_INDEX) @QueryParam(value = ApiConstants.START_INDEX) int startIndex,
            @Parameter(description = "Attribute whose value will be used to order the returned response") @DefaultValue(ApiConstants.INUM) @QueryParam(value = ApiConstants.SORT_BY) String sortBy,
            @Parameter(description = "Order in which the sortBy param is applied. Allowed values are \"ascending\" and \"descending\"") @DefaultValue(ApiConstants.ASCENDING) @QueryParam(value = ApiConstants.SORT_ORDER) String sortOrder,
            @Parameter(description = "Field and value pair for seraching", examples = @ExampleObject(name = "Field value example", value = "mail=abc@mail.com,jansStatus=true")) @DefaultValue("") @QueryParam(value = ApiConstants.FIELD_VALUE_PAIR) String fieldValuePair)
            throws IllegalAccessException, InvocationTargetException {
        if (logger.isInfoEnabled()) {
            logger.info(
                    "User search param - limit:{}, pattern:{}, startIndex:{}, sortBy:{}, sortOrder:{}, fieldValuePair:{}",
                    escapeLog(limit), escapeLog(pattern), escapeLog(startIndex), escapeLog(sortBy),
                    escapeLog(sortOrder), escapeLog(fieldValuePair));
        }

        SearchRequest searchReq = createSearchRequest(userMgmtSrv.getPeopleBaseDn(), pattern, sortBy, sortOrder,
                startIndex, limit, null, userMgmtSrv.getUserExclusionAttributesAsString(), mgtUtil.getRecordMaxCount(),
                fieldValuePair, CustomUser.class);
        validateSearchAttributes(searchReq);

        UserPagedResult result = null;
        try {
            logger.error(" getSelfOnlyInum(ApiConstants.READ_REQUEST, servletRequest):{}",
                    getSelfOnlyInum(ApiConstants.READ_REQUEST, servletRequest));
            result = this.doSearch(searchReq, true, getSelfOnlyInum(ApiConstants.READ_REQUEST, servletRequest));
        } catch (IllegalAccessException | InvocationTargetException ex) {
            throw ex;
        } catch (Exception ex) {
            handleException(ex, "FETCH_DATA_ERROR");
        }
        return Response.ok(result).build();
    }

    /**
     * Retrieve the user identified by its inum and return it as a CustomUser in the
     * response.
     *
     * @param inum the user's unique inum identifier
     * @return a Response whose entity is the matching CustomUser
     * @throws IllegalAccessException    if a reflection access error occurs while
     *                                   converting the user
     * @throws InvocationTargetException if a reflection invocation error occurs
     *                                   while converting the user
     */
    @Operation(summary = "Get User by Inum", description = "Get User by Inum", operationId = "get-user-by-inum", tags = {
            "Configuration – User Management" }, security = {
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_READ_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_WRITE_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_ADMIN_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.SUPER_ADMIN_READ_ACCESS }) })
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = CustomUser.class, description = "CustomUser identified by inum"), examples = @ExampleObject(name = "Response json example", value = "example/user/user.json"))),
            @ApiResponse(responseCode = "401", description = "Unauthorized"),
            @ApiResponse(responseCode = "404", description = "Not Found"),
            @ApiResponse(responseCode = "500", description = "InternalServerError") })
    @GET
    @ProtectedApi(scopes = { ApiAccessConstants.USER_READ_ACCESS }, groupScopes = {
            ApiAccessConstants.USER_WRITE_ACCESS }, superScopes = { ApiAccessConstants.USER_ADMIN_ACCESS,
                    ApiAccessConstants.SUPER_ADMIN_READ_ACCESS })
    @Path(ApiConstants.INUM_PATH)
    public Response getUserByInum(@Context HttpServletRequest servletRequest,
            @Parameter(description = "User identifier") @PathParam(ApiConstants.INUM) @NotNull String inum)
            throws IllegalAccessException, InvocationTargetException {
        if (logger.isInfoEnabled()) {
            logger.info("User search by inum:{}", escapeLog(inum));
        }
        CustomUser customUser = null;
        try {

            // validate user role-permission
            validateUserPermission(inum, ApiConstants.READ_REQUEST, servletRequest);

            User user = userMgmtSrv.getUserBasedOnInum(inum);
            checkResourceNotNull(user, USER);
            logger.debug(USER_PLACEHOLDER, user);

            // excludedAttributes
            user = excludeUserAttributes(user);
            logger.debug(USER_PLACEHOLDER, user);

            // get custom user
            customUser = getCustomUser(user, true);
            logger.info("customUser:{}", customUser);
        } catch (Exception ex) {
            handleException(ex, "FETCH_DATA_ERROR");
        }
        return Response.ok(customUser).build();
    }

    /**
     * Create a new user from the provided CustomUser payload.
     *
     * @param customUser              the CustomUser payload containing user
     *                                attributes to persist
     * @param removeNonLDAPAttributes if true, non‑LDAP attributes will be removed
     *                                from the request before persisting
     * @return the created CustomUser populated with persisted attributes
     * @throws NoSuchMethodException     if an expected method is not found during
     *                                   attribute mapping
     * @throws IllegalAccessException    if a reflective access error occurs while
     *                                   mapping attributes
     * @throws InvocationTargetException if an invoked method throws an exception
     *                                   during attribute mapping
     */
    @Operation(summary = "Create new User", description = "Create new User", operationId = "post-user", tags = {
            "Configuration – User Management" }, security = {
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_WRITE_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_ADMIN_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.SUPER_ADMIN_WRITE_ACCESS }) })
    @RequestBody(description = "User object", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = CustomUser.class), examples = @ExampleObject(name = "Request json example", value = "example/user/user-post.json")))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201", description = "Created", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = CustomUser.class, description = "Created Object"), examples = @ExampleObject(name = "Response json example", value = "example/user/user.json"))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "BadRequestException"))),
            @ApiResponse(responseCode = "401", description = "Unauthorized"),
            @ApiResponse(responseCode = "404", description = "Not Found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "NotFoundException"))),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "InternalServerError"))), })
    @POST
    @ProtectedApi(scopes = { ApiAccessConstants.USER_WRITE_ACCESS }, groupScopes = {}, superScopes = {
            ApiAccessConstants.USER_ADMIN_ACCESS, ApiAccessConstants.SUPER_ADMIN_WRITE_ACCESS })
    public Response createUser(@Context HttpServletRequest servletRequest, @Valid CustomUser customUser,
            @Parameter(description = "Boolean flag to indicate if attributes to be removed for non-LDAP DB. Default value is true, indicating non-LDAP attributes will be removed from request.") @DefaultValue("true") @QueryParam(value = ApiConstants.REMOVE_NON_LDAP_ATTRIBUTES) boolean removeNonLDAPAttributes)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        if (logger.isInfoEnabled()) {
            logger.info("User details to be added - customUser:{}, removeNonLDAPAttributes:{}", escapeLog(customUser),
                    removeNonLDAPAttributes);
        }

        try {
            // get User object
            User user = setUserAttributes(customUser);

            // parse birthdate if present
            userMgmtSrv.parseBirthDateAttribute(user);
            logger.debug("Create  user:{}", user);

            // checking mandatory attributes
            checkMissingAttributes(user, null);
            ignoreCustomAttributes(user, removeNonLDAPAttributes);
            validateUser(user, false);
            validateAttributes(user);
            validateRoleChange(Collections.emptySet(), userMgmtSrv.getAdminUIRoles(user), ApiConstants.WRITE_REQUEST,
                    servletRequest);

            logger.info("Service call to create user:{}", user);

            user = userMgmtSrv.addUser(user, true);
            logger.info("User created {}", user);

            // excludedAttributes
            user = excludeUserAttributes(user);

            // get custom user
            customUser = getCustomUser(user, removeNonLDAPAttributes);
            logger.info("newly created customUser:{}", customUser);
        } catch (Exception ex) {
            handleException(ex, "CREATE_USER_ERROR");
        }
        return Response.status(Response.Status.CREATED).entity(customUser).build();
    }

    /**
     * Update an existing user from the provided CustomUser payload.
     *
     * Applies validation, optional removal of non‑LDAP attributes, and persists the
     * changes; the response contains the updated CustomUser.
     *
     * @param customUser              the CustomUser representation containing
     *                                updated user fields
     * @param removeNonLDAPAttributes if true, remove attributes that are not mapped
     *                                to LDAP before processing
     * @return a Response with status 200 OK containing the updated CustomUser as
     *         JSON
     * @throws NoSuchMethodException     if a required accessor/mutator method is
     *                                   not found while mapping attributes
     * @throws IllegalAccessException    if a reflection access error occurs while
     *                                   mapping attributes
     * @throws InvocationTargetException if an invoked method throws an exception
     *                                   while mapping attributes
     */
    @Operation(summary = "Update User", description = "Update User", operationId = "put-user", tags = {
            "Configuration – User Management" }, security = {
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_WRITE_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_ADMIN_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.SUPER_ADMIN_WRITE_ACCESS }) })
    @RequestBody(description = "User object", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = CustomUser.class), examples = @ExampleObject(name = "Request json example", value = "example/user/user.json")))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = CustomUser.class), examples = @ExampleObject(name = "Response json example", value = "example/user/user.json"))),
            @ApiResponse(responseCode = "400", description = "Bad Request", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "BadRequestException"))),
            @ApiResponse(responseCode = "401", description = "Unauthorized"),
            @ApiResponse(responseCode = "404", description = "Not Found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "NotFoundException"))),
            @ApiResponse(responseCode = "409", description = "Conflict", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "Conflict"))),
            @ApiResponse(responseCode = "500", description = "InternalServerError", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ApiError.class, description = "InternalServerError"))), })
    @PUT
    @ProtectedApi(scopes = { ApiAccessConstants.USER_WRITE_ACCESS }, groupScopes = {}, superScopes = {
            ApiAccessConstants.USER_ADMIN_ACCESS, ApiAccessConstants.SUPER_ADMIN_WRITE_ACCESS })
    public Response updateUser(@Context HttpServletRequest servletRequest, @Valid CustomUser customUser,
            @Parameter(description = "Boolean flag to indicate if attributes to be removed for non-LDAP DB. Default value is true, indicating non-LDAP attributes will be removed from request.") @DefaultValue("true") @QueryParam(value = ApiConstants.REMOVE_NON_LDAP_ATTRIBUTES) boolean removeNonLDAPAttributes)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        if (logger.isInfoEnabled()) {
            logger.info("User details to be updated - customUser:{}, removeNonLDAPAttributes:{}", escapeLog(customUser),
                    removeNonLDAPAttributes);
        }

        try {
            // get User object
            User user = setUserAttributes(customUser);
            checkResourceNotNull(user, USER);
            logger.debug(USER_PLACEHOLDER, user);

            // validate user role-permission
            String candidateUserInum = user.getAttribute("inum");
            validateUserPermission(candidateUserInum, ApiConstants.WRITE_REQUEST, servletRequest);

            // persistence target is the stored record of the submitted inum, never a
            // caller-supplied DN
            String userInum = user.getAttribute(INUM);
            User existingUser = StringUtils.isBlank(userInum) ? null : userMgmtSrv.getUserBasedOnInum(userInum);
            checkResourceNotNull(existingUser, USER);
            if (existingUser != null) {
                user.setDn(existingUser.getDn());
            }

            // no status in the request keeps the stored one, so a PUT cannot lift a lock by
            // omission
            boolean keepStoredStatus = customUser.getStatus() == null;
            if (keepStoredStatus) {
                user.setStatus(existingUser.getStatus());
            }

            // validate user role-change
            validateRoleChange(userMgmtSrv.getAdminUIRoles(existingUser), userMgmtSrv.getAdminUIRoles(user),
                    ApiConstants.WRITE_REQUEST, servletRequest);

            // parse birthdate if present
            userMgmtSrv.parseBirthDateAttribute(user);
            logger.debug("Create  user:{}", user);

            // checking mandatory attributes
            List<String> excludeAttributes = List.of(USER_PWD);
            checkMissingAttributes(user, excludeAttributes);
            ignoreCustomAttributes(user, removeNonLDAPAttributes);
            validateUser(user, true);
            validateAttributes(user);

            logger.info("Call update user:{}", user);

            user = userMgmtSrv.updateUser(user, existingUser,
                    canChangeAdminUIRole(ApiConstants.WRITE_REQUEST, servletRequest), keepStoredStatus);
            checkResourceNotNull(user, USER);
            logger.info("Updated user:{}", user);

            // excludedAttributes
            user = excludeUserAttributes(user);

            // get custom user
            customUser = getCustomUser(user, removeNonLDAPAttributes);
            logger.info("updated customUser:{}", customUser);
        } catch (Exception ex) {
            handleException(ex, "UPDATE_USER_ERROR");
        }
        return Response.ok(customUser).build();

    }

    /**
     * Apply a user patch for the user identified by the given inum and return the
     * patched CustomUser.
     *
     * Attempts to load the existing user, optionally removes non-LDAP attributes
     * from the request, applies the provided patch, excludes configured attributes
     * from the result, and converts the updated record to a CustomUser for the
     * response.
     *
     * @param inum                    the identifier of the user to patch
     * @param userPatchRequest        the patch operations to apply to the user
     * @param removeNonLDAPAttributes when true, remove attributes that are not
     *                                stored in LDAP from the request before
     *                                patching
     * @return the patched CustomUser
     * @throws IllegalAccessException    if an access error occurs while reflecting
     *                                   or copying attributes
     * @throws InvocationTargetException if an invoked method throws an exception
     *                                   during attribute handling
     * @throws JsonPatchException        if the patch payload is invalid or cannot
     *                                   be applied
     * @throws IOException               if an I/O error occurs while processing the
     *                                   patch
     */
    @Operation(summary = "Patch user properties by Inum", description = "Patch user properties by Inum", operationId = "patch-user-by-inum", tags = {
            "Configuration – User Management" }, security = {
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_WRITE_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_ADMIN_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.SUPER_ADMIN_WRITE_ACCESS }) })
    @RequestBody(description = "UserPatchRequest", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = UserPatchRequest.class), examples = @ExampleObject(name = "Request json example", value = "example/user/user-patch.json")))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Ok", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = CustomUser.class, description = "Patched CustomUser Object"), examples = @ExampleObject(name = "Response json example", value = "example/user/user.json"))),
            @ApiResponse(responseCode = "400", description = "Bad Request"),
            @ApiResponse(responseCode = "401", description = "Unauthorized"),
            @ApiResponse(responseCode = "404", description = "Not Found"),
            @ApiResponse(responseCode = "409", description = "Conflict"),
            @ApiResponse(responseCode = "500", description = "InternalServerError") })
    @PATCH
    @ProtectedApi(scopes = { ApiAccessConstants.USER_WRITE_ACCESS }, groupScopes = {}, superScopes = {
            ApiAccessConstants.USER_ADMIN_ACCESS, ApiAccessConstants.SUPER_ADMIN_WRITE_ACCESS })
    @Path(ApiConstants.INUM_PATH)
    public Response patchUser(@Context HttpServletRequest servletRequest,
            @Parameter(description = "User identifier") @PathParam(ApiConstants.INUM) @NotNull String inum,
            @NotNull UserPatchRequest userPatchRequest,
            @Parameter(description = "Boolean flag to indicate if attributes to be removed for non-LDAP DB. Default value is true, indicating non-LDAP attributes will be removed from request.") @DefaultValue("true") @QueryParam(value = ApiConstants.REMOVE_NON_LDAP_ATTRIBUTES) boolean removeNonLDAPAttributes)
            throws IllegalAccessException, InvocationTargetException, JsonPatchException, IOException {
        if (logger.isInfoEnabled()) {
            logger.info("User:{} to be patched with :{}, removeNonLDAPAttributes:{} ", escapeLog(inum),
                    escapeLog(userPatchRequest), removeNonLDAPAttributes);
        }
        CustomUser customUser = null;
        try {
            // check if user exists
            User existingUser = userMgmtSrv.getUserBasedOnInum(inum);

            // validate user role-permission
            String candidateUserInum = existingUser.getAttribute("inum");
            validateUserPermission(candidateUserInum, ApiConstants.WRITE_REQUEST, servletRequest);

            // parse birthdate if present
            userMgmtSrv.parseBirthDateAttribute(existingUser);
            checkResourceNotNull(existingUser, USER);
            ignoreCustomAttributes(existingUser, removeNonLDAPAttributes);

            // patch user
            existingUser = userMgmtSrv.patchUser(inum, userPatchRequest,
                    canChangeAdminUIRole(ApiConstants.WRITE_REQUEST, servletRequest));
            checkResourceNotNull(existingUser, USER);
            logger.debug("Patched user:{}", existingUser);

            // excludedAttributes
            existingUser = excludeUserAttributes(existingUser);

            // get custom user
            customUser = getCustomUser(existingUser, removeNonLDAPAttributes);
            logger.info("patched customUser:{}", customUser);
        } catch (Exception ex) {
            handleException(ex, "UPDATE_USER_PATCH_ERROR");
        }
        return Response.ok(customUser).build();
    }

    /**
     * Delete a user identified by the given inum.
     *
     * @param inum the user's unique inum identifier
     * @return an HTTP 204 No Content response when the user is successfully deleted
     */
    @Operation(summary = "Delete User", description = "Delete User", operationId = "delete-user", tags = {
            "Configuration – User Management" }, security = {
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_DELETE_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.USER_ADMIN_ACCESS }),
                    @SecurityRequirement(name = "oauth2", scopes = { ApiAccessConstants.SUPER_ADMIN_DELETE_ACCESS }) })
    @ApiResponses(value = { @ApiResponse(responseCode = "204", description = "No Content"),
            @ApiResponse(responseCode = "401", description = "Unauthorized"),
            @ApiResponse(responseCode = "404", description = "Not Found"),
            @ApiResponse(responseCode = "500", description = "InternalServerError") })
    @DELETE
    @Path(ApiConstants.INUM_PATH)
    @ProtectedApi(scopes = { ApiAccessConstants.USER_DELETE_ACCESS }, groupScopes = {}, superScopes = {
            ApiAccessConstants.USER_ADMIN_ACCESS, ApiAccessConstants.SUPER_ADMIN_DELETE_ACCESS })
    public Response deleteUser(@Context HttpServletRequest servletRequest,
            @Parameter(description = "User identifier") @PathParam(ApiConstants.INUM) @NotNull String inum) {
        if (logger.isInfoEnabled()) {
            logger.info("User to be deleted - inum:{} ", escapeLog(inum));
        }
        try {
            // validate user role-permission
            validateUserPermission(inum, ApiConstants.DELETE_REQUEST, servletRequest);

            User user = userMgmtSrv.getUserBasedOnInum(inum);

            checkResourceNotNull(user, USER);
            userMgmtSrv.removeUser(user);
        } catch (Exception ex) {
            handleException(ex, "UPDATE_USER_DELETE_ERROR");
        }
        return Response.noContent().build();
    }

    private UserPagedResult doSearch(SearchRequest searchReq, boolean removeNonLDAPAttributes, String restrictToInum)
            throws IllegalAccessException, InvocationTargetException {
        if (logger.isInfoEnabled()) {
            logger.info("User search params - searchReq:{}, removeNonLDAPAttributes:{}, restrictToInum:{} ",
                    escapeLog(searchReq), removeNonLDAPAttributes, escapeLog(restrictToInum));
        }

        PagedResult<User> pagedResult = userMgmtSrv.searchUsers(searchReq, restrictToInum);
        if (logger.isTraceEnabled()) {
            logger.debug("PagedResult  - pagedResult:{}", pagedResult);
        }

        UserPagedResult pagedCustomUser = new UserPagedResult();
        if (pagedResult != null) {
            logger.debug("Users fetched  - pagedResult.getEntries():{}", pagedResult.getEntries());
            List<User> users = pagedResult.getEntries();

            // excludedAttributes
            users = userMgmtSrv.excludeAttributes(users, searchReq.getExcludedAttributesStr());
            logger.debug("Users fetched  - users:{}", users);

            // get customUser()
            List<CustomUser> customUsers = getCustomUserList(users, removeNonLDAPAttributes);
            pagedCustomUser.setStart(pagedResult.getStart());
            pagedCustomUser.setEntriesCount(pagedResult.getEntriesCount());
            pagedCustomUser.setTotalEntriesCount(pagedResult.getTotalEntriesCount());
            pagedCustomUser.setEntries(customUsers);
        }

        logger.info("User pagedCustomUser:{}", pagedCustomUser);
        return pagedCustomUser;

    }

    private User excludeUserAttributes(User user) throws IllegalAccessException, InvocationTargetException {
        return userMgmtSrv.excludeAttributes(user, userMgmtSrv.getUserExclusionAttributesAsString());
    }

    private void checkMissingAttributes(User user, List<String> excludeAttributes)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException, ApiApplicationException {
        String missingAttributes = userMgmtSrv.checkMandatoryFields(user, excludeAttributes);
        logger.debug("missingAttributes:{}", missingAttributes);

        if (StringHelper.isEmpty(missingAttributes)) {
            return;
        }

        throw new ApiApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                String.format(ApiErrorResponse.MISSING_ATTRIBUTES.getDescription(), missingAttributes));
    }

    private void validateUser(User user, boolean isUpdate) throws ApiApplicationException {
        logger.info(USER_UPDATE_FLAG_PLACEHOLDER, user, isUpdate);

        if (user == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();

        // check if user with same name and email already exists
        String msg = this.validateUserName(user, isUpdate);
        if (StringUtils.isNotBlank(msg)) {
            sb.append(msg);
        }
        msg = this.validateUserEmail(user, isUpdate);
        if (StringUtils.isNotBlank(msg)) {
            sb.append(msg);
        }

        if (sb.length() > 0) {
            throw new ApiApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                    String.format(ApiErrorResponse.GENERAL_ERROR.getDescription(), sb.toString()));
        }
    }

    private String validateUserName(User user, boolean isUpdate) {
        logger.info(USER_UPDATE_FLAG_PLACEHOLDER, user, isUpdate);

        String msg = null;

        if (user == null) {
            return msg;
        }

        // check if user with same name already exists
        final String inum = user.getAttribute("inum");
        final String name = user.getUserId();

        List<User> sameNameUser = userMgmtSrv.getUserByName(name);
        logger.info(" sameNameUser:{}", sameNameUser);

        // name validation
        if (sameNameUser != null && !sameNameUser.isEmpty()) {

            List<User> users = null;
            if (isUpdate) {
                users = sameNameUser.stream().filter(e -> !e.getAttribute("inum").equalsIgnoreCase(inum))
                        .collect(Collectors.toList());
            } else {
                users = sameNameUser.stream().filter(e -> e.getUserId().equalsIgnoreCase(name))
                        .collect(Collectors.toList());
            }

            if ((users != null && !users.isEmpty())) {
                msg = String.format(ApiErrorResponse.SAME_NAME_USER_EXISTS_ERROR.getDescription(), name);
            }
        }
        return msg;
    }

    private String validateUserEmail(User user, boolean isUpdate) {
        logger.info(USER_UPDATE_FLAG_PLACEHOLDER, user, isUpdate);

        String msg = null;

        if (user == null) {
            return msg;
        }
        // check if user with same email already exists
        final String inum = user.getAttribute("inum");
        final String email = user.getAttribute(MAIL);
        List<User> sameEmailUser = userMgmtSrv.getUserByEmail(email);
        logger.info(" sameEmailUser:{}", sameEmailUser);

        // email validation
        if (sameEmailUser != null && !sameEmailUser.isEmpty()) {

            List<User> usersList = null;
            if (isUpdate) {
                usersList = sameEmailUser.stream().filter(e -> !e.getAttribute("inum").equalsIgnoreCase(inum))
                        .collect(Collectors.toList());
            }

            if (!isUpdate || (usersList != null && !usersList.isEmpty())) {
                msg = String.format(ApiErrorResponse.SAME_NAME_EMAIL_EXISTS_ERROR.getDescription(), email);
            }
        }

        return msg;
    }

    private void validateAttributes(User user) {
        userMgmtSrv.validateAttributes(user.getCustomAttributes());
    }

    private List<CustomUser> getCustomUserList(List<User> users, boolean removeNonLDAPAttributes) {
        List<CustomUser> customUserList = new ArrayList<>();
        if (users == null || users.isEmpty()) {
            return customUserList;
        }

        for (User user : users) {
            CustomUser customUser = new CustomUser();
            setParentAttributes(customUser, user, removeNonLDAPAttributes);
            customUserList.add(customUser);
            ignoreCustomAttributes(customUser, removeNonLDAPAttributes);
        }
        logger.debug("Custom Users - customUserList:{}", customUserList);
        return customUserList;
    }

    private CustomUser getCustomUser(User user, Boolean ignoreCustomAttributes) {
        CustomUser customUser = new CustomUser();
        if (user == null) {
            return customUser;
        }
        setParentAttributes(customUser, user, ignoreCustomAttributes);
        logger.debug("Custom User - customUser:{}", customUser);
        return customUser;
    }

    public CustomUser setParentAttributes(CustomUser customUser, User user, boolean removeNonLDAPAttributes) {
        customUser.setBaseDn(user.getBaseDn());
        customUser.setCreatedAt(user.getCreatedAt());
        customUser.setCustomAttributes(user.getCustomAttributes());
        customUser.setCustomObjectClasses(user.getCustomObjectClasses());
        customUser.setDn(user.getDn());
        customUser.setOxAuthPersistentJwt(user.getOxAuthPersistentJwt());
        customUser.setUpdatedAt(user.getUpdatedAt());
        customUser.setUserId(user.getUserId());
        customUser.setStatus(user.getStatus());
        ignoreCustomAttributes(customUser, removeNonLDAPAttributes);
        return setCustomUserAttributes(customUser, user);
    }

    public CustomUser setCustomUserAttributes(CustomUser customUser, User user) {
        customUser.setMail(user.getAttribute(MAIL));
        customUser.setDisplayName(user.getAttribute(DISPLAY_NAME));
        customUser.setGivenName(user.getAttribute(GIVEN_NAME));
        customUser.setUserPassword(user.getAttribute(USER_PWD));
        customUser.setInum(user.getAttribute(INUM));
        customUser.setStatus(user.getStatus());

        customUser.removeAttribute(MAIL);
        customUser.removeAttribute(DISPLAY_NAME);
        customUser.removeAttribute(GIVEN_NAME);
        customUser.removeAttribute(USER_PWD);
        customUser.removeAttribute(INUM);

        return customUser;
    }

    private User setUserAttributes(CustomUser customUser) {
        User user = new User();
        user.setBaseDn(customUser.getBaseDn());
        user.setCreatedAt(customUser.getCreatedAt());
        user.setCustomAttributes(customUser.getCustomAttributes());
        user.setCustomObjectClasses(customUser.getCustomObjectClasses());
        user.setDn(customUser.getDn());
        user.setOxAuthPersistentJwt(customUser.getOxAuthPersistentJwt());
        user.setUpdatedAt(customUser.getUpdatedAt());
        user.setUserId(customUser.getUserId());
        user.setStatus((customUser.getStatus() != null ? customUser.getStatus() : GluuStatus.ACTIVE));

        return setUserCustomAttributes(customUser, user);
    }

    private User setUserCustomAttributes(CustomUser customUser, User user) {
        if (StringUtils.isNotBlank(customUser.getMail())) {
            user.setAttribute(MAIL, customUser.getMail(), false);
        }

        user.setAttribute(DISPLAY_NAME, customUser.getDisplayName(), false);
        user.setAttribute(GIVEN_NAME, customUser.getGivenName(), false);
        if (StringUtils.isNotBlank(customUser.getUserPassword())) {
            user.setAttribute(USER_PWD, customUser.getUserPassword(), false);
        }
        if (StringUtils.isNotBlank(customUser.getInum())) {
            user.setAttribute(INUM, customUser.getInum(), false);
        }

        return user;
    }

    private User ignoreCustomAttributes(User user, boolean removeNonLDAPAttributes) {
        logger.info(
                "validate User CustomObjectClasses - User user:{}, removeNonLDAPAttributes:{}, user.getCustomObjectClasses():{}, userMgmtSrv.getPersistenceType():{}, userMgmtSrv.isLDAP():?{}",
                user, removeNonLDAPAttributes, user.getCustomObjectClasses(), userMgmtSrv.getPersistenceType(),
                userMgmtSrv.isLDAP());

        if (removeNonLDAPAttributes) {
            return userMgmtSrv.ignoreCustomObjectClassesForNonLDAP(user);
        }

        return user;
    }

    /**
     * Applies the direct-read policy to listing: a non-admin logged-in user may
     * only list their own entry.
     *
     * @return the logged-in user's inum when the listing must be limited to it,
     *         otherwise {@code null}
     */
    private String getSelfOnlyInum(String httpRequestMethod, HttpServletRequest servletRequest)
            throws ApiApplicationException {
        logger.error("\n\n UserResource::getSelfOnlyInum() - authUtil.isUserRolePermissionValidationEnabled():{}",
                authUtil.isUserRolePermissionValidationEnabled());

        boolean performUserRoleCheck = performUserRoleCheck(servletRequest);
        logger.error("\n\n UserResource::getSelfOnlyInum() - performUserRoleCheck:{}", performUserRoleCheck);
        if (performUserRoleCheck) {
            return null;
        }

        String loggedInUserInum = this.getContextUserInum(servletRequest);
        logger.error("\n\n UserResource::getSelfOnlyInum() - loggedInUserInum:{}", loggedInUserInum);
        if (StringUtils.isBlank(loggedInUserInum)) {
            return null;
        }
        logger.error(
                "\n\n UserResource::getSelfOnlyInum() - isAdminUser(loggedInUserInum, httpRequestMethod, servletRequest):{}",
                isAdminUser(loggedInUserInum, httpRequestMethod, servletRequest));
        return isAdminUser(loggedInUserInum, httpRequestMethod, servletRequest) ? null : loggedInUserInum;
    }

    private void validateSearchAttributes(SearchRequest searchReq) {
        Set<String> restricted = new HashSet<>();
        restricted.add(USER_PWD.toLowerCase());
        List<String> exclusionAttributes = authUtil.getUserExclusionAttributes();
        if (exclusionAttributes != null) {
            exclusionAttributes.stream().filter(Objects::nonNull).map(String::toLowerCase).forEach(restricted::add);
        }

        String sortBy = searchReq.getSortBy();
        if (StringUtils.isNotBlank(sortBy)
                && (!SEARCH_ATTRIBUTE_PATTERN.matcher(sortBy).matches() || restricted.contains(sortBy.toLowerCase()))) {
            throwBadRequestException("Invalid sortBy attribute.");
        }

        if (searchReq.getFieldValueMap() != null) {
            for (String field : searchReq.getFieldValueMap().keySet()) {
                if (field == null || !SEARCH_ATTRIBUTE_PATTERN.matcher(field).matches()
                        || restricted.contains(field.toLowerCase())) {
                    throwBadRequestException("Search on attribute '" + escapeLog(field) + "' is not allowed.");
                }
            }
        }
    }

    private void validateRoleChange(Set<String> currentRoles, Set<String> requestedRoles, String httpRequestMethod,
            HttpServletRequest servletRequest) throws ApiApplicationException {
        if (currentRoles.equals(requestedRoles) || canChangeAdminUIRole(httpRequestMethod, servletRequest)) {
            return;
        }
        throw new ApiApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                String.format(ApiErrorResponse.GENERAL_ERROR.getDescription(),
                        "Not authorized to change '" + userMgmtSrv.getRoleAttributeName() + "'"));
    }

    private boolean canChangeAdminUIRole(String httpRequestMethod, HttpServletRequest servletRequest) {

        String loggedInUserInum = this.getContextUserInum(servletRequest);
        String clientId = this.getContextClientId(servletRequest);
        logger.info(
                " UserResource::canChangeAdminUIRole() - loggedInUserInum:{}, clientId:{}, isRolePermissionExemptClient(clientId):{} ",
                loggedInUserInum, clientId, isRolePermissionExemptClient(clientId));

        if (!authUtil.isUserRolePermissionValidationEnabled() || isRolePermissionExemptClient(clientId)) {
            return true;
        }

        if (StringUtils.isBlank(loggedInUserInum)) {
            return true;
        }

        try {
            return isAdminUser(loggedInUserInum, httpRequestMethod, servletRequest);
        } catch (ApiApplicationException e) {
            return false;
        }
    }

    private void validateUserPermission(String candidateUserInum, String httpRequestMethod,
            HttpServletRequest servletRequest) throws ApiApplicationException {
        if (logger.isInfoEnabled()) {
            logger.info(
                    "UserResource::validateUserPermission() - candidateUserInum:{}, httpRequestMethod:{}, authUtil.isUserRolePermissionValidationEnabled():{}",
                    escapeLog(candidateUserInum), httpRequestMethod, authUtil.isUserRolePermissionValidationEnabled());
        }

        // If user-role-permission validation is not enabled return
        boolean performUserRoleCheck = performUserRoleCheck(servletRequest);
        logger.error("\n\n UserResource::validateUserPermission() - performUserRoleCheck:{}", performUserRoleCheck);
        if (performUserRoleCheck) {
            return;
        }

        String loggedInUserInum = this.getContextUserInum(servletRequest);
        logger.info(" loggedInUserInum:{}", loggedInUserInum);

        // Return if user is updating own profile
        logger.info("UserResource::validateUserPermission() loggedInUserInum:{}, candidateUserInum :{}",
                loggedInUserInum, candidateUserInum);

        if (StringUtils.isNotBlank(candidateUserInum) && candidateUserInum.equals(loggedInUserInum)) {
            logger.info("UserResource::validateUserPermission() - loggedInUserInum:{} user is updating own profile :{}",
                    loggedInUserInum, candidateUserInum);
            return;
        }

        // logged-in user updating other user profile - validate permission
        validateUserPermission(loggedInUserInum, candidateUserInum, httpRequestMethod, servletRequest);
    }

    private void validateUserPermission(String loggedInUserInum, String candidateUserInum, String httpRequestMethod,
            HttpServletRequest servletRequest) throws ApiApplicationException {

        if (logger.isInfoEnabled()) {
            logger.info("validateUserPermission - loggedInUserInum:{}, candidateUserInum:{}, httpRequestMethod:{}",
                    loggedInUserInum, escapeLog(candidateUserInum), httpRequestMethod);
        }

        // check if user has `admin` role or permission
        boolean isAdmin = isAdminUser(loggedInUserInum, httpRequestMethod, servletRequest);
        logger.info("validateUserPermission - User isAdmin:{}", isAdmin);

        // if updating others profile and does not have role/permission
        if (StringUtils.isNotBlank(candidateUserInum) && !isAdmin) {
            String errMsg = String.format(USER_PERMISSION_ERROR_MSG.toString(),
                    (loggedInUserInum != null) ? loggedInUserInum : "", candidateUserInum);
            logger.error("validateUserPermission - errMsg:{}", errMsg);

            throw new ApiApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                    String.format(ApiErrorResponse.GENERAL_ERROR.getDescription(), errMsg));
        }
    }

    private boolean isAdminUser(String loggedInUserInum, String httpRequestMethod, HttpServletRequest servletRequest)
            throws ApiApplicationException {
        logger.error("\n\n UserResource::isAdminUser() - loggedInUserInum:{}, httpRequestMethod:{}", loggedInUserInum,
                httpRequestMethod);
        boolean isAdmin = false;

        if (StringUtils.isBlank(loggedInUserInum)) {
            return isAdmin;
        }

        // Get User details based on user inum
        User loggedInUser = authUtil.getUserByInum(loggedInUserInum);
        logger.error("\n\n UserResource::isAdminUser() - loggedInUser:{}", loggedInUser);
        if (loggedInUser == null) {
            throw new ApiApplicationException(Response.Status.BAD_REQUEST.getStatusCode(),
                    String.format(ApiErrorResponse.GENERAL_ERROR.getDescription(),
                            new StringBuilder(LOGGED_IN_USER).append(loggedInUserInum).append("} details not found")));
        }

        // validation based role of user-inum header attribute
        List<String> loggedInUserRoleList = authUtil.getUserRole(loggedInUser);
        logger.error(
                "\n\n UserResource::isAdminUser() - this.getLoggedInUserRole(servletRequest):{}, loggedInUserRoleList:{}, authUtil.getAdminRoleNames():{}",
                this.getLoggedInUserRole(servletRequest), loggedInUserRoleList, authUtil.getAdminRoleNames());

        // check if `admin-role
        if (loggedInUserRoleList != null && !loggedInUserRoleList.isEmpty()) {
            isAdmin = authUtil.containsAnyElement(loggedInUserRoleList, authUtil.getAdminRoleNames());
        }

        logger.error("\n\n UserResource::isAdminUser() - loggedInUser.getUserId():{}, isAdmin:{}",
                loggedInUser.getUserId(), isAdmin);

        // check permission if loggedInUser is null or does not have `admin` role
        if (!isAdmin) {
            isAdmin = userHasAdminScope(httpRequestMethod, servletRequest);
        }
        logger.info(" Final isAdmin - this.getContextUserInum(servletRequest):{}, isAdmin:{}",
                this.getContextUserInum(servletRequest), isAdmin);

        return isAdmin;
    }

    private boolean userHasAdminScope(String httpRequestMethod, HttpServletRequest servletRequest) {
        logger.error(
                "  UserResource::userHasAdminScope() - httpRequestMethod:{}, this.getContextUserInum(servletRequest):{}, getContextScope(servletRequest):{}, getResourceScope(servletRequest):{}",
                httpRequestMethod, this.getContextUserInum(servletRequest), getContextScope(servletRequest),
                getResourceScope(servletRequest));

        boolean hasAdminScope = authUtil.containsAnyElement(getContextScope(servletRequest),
                getResourceScope(servletRequest));
        logger.error("this.getContextUserInum(servletRequest):{}, hasAdminScope:{}",
                this.getContextUserInum(servletRequest), hasAdminScope);

        return hasAdminScope;
    }

    private List<String> getContextScope(HttpServletRequest servletRequest) {
        List<String> scopes = null;
        if (servletRequest == null) {
            return scopes;
        }

        logger.error("\n\n\n UserResource::getContextScope() - AuthUtil.getListFromObject(servletRequest.getAttribute(Constants.TOKEN_SCOPES):{}",
                AuthUtil.getListFromObject(servletRequest.getAttribute(Constants.TOKEN_SCOPES)));
        return AuthUtil.getListFromObject(servletRequest.getAttribute(Constants.TOKEN_SCOPES));
    }

    private List<String> getResourceScope(HttpServletRequest servletRequest) {
        List<String> scopes = null;
        if (servletRequest == null) {
            return scopes;
        }
        logger.error("\n\n\n UserResource::getResourceScope() - AuthUtil.getListFromObject(servletRequest.getAttribute(Constants.RESOURCE_SCOPES):{}",
                AuthUtil.getListFromObject(servletRequest.getAttribute(Constants.RESOURCE_SCOPES)));
        return AuthUtil.getListFromObject(servletRequest.getAttribute(Constants.RESOURCE_SCOPES));
    }

    private String getContextUserInum(HttpServletRequest servletRequest) {
        String userInum = null;
        if (servletRequest == null) {
            return userInum;
        }
        logger.error(
                "\n\n\n UserResource::getContextUserInum() - AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.USER_INUM)).orElse(null):{}",
                AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.USER_INUM)).orElse(null));
        return AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.USER_INUM)).orElse(null);
    }

    private String getContextClientId(HttpServletRequest servletRequest) {
        String clientId = null;
        if (servletRequest == null) {
            return clientId;
        }
        logger.error(
                "\n\n\n UserResource::getContextClientId() - AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.CLIENT_ID)).orElse(null):{}",
                AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.CLIENT_ID)).orElse(null));
        return AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.CLIENT_ID)).orElse(null);
    }

    private List<String> getLoggedInUserRole(HttpServletRequest servletRequest) {
        List<String> userRoleList = null;
        if (servletRequest == null) {
            return userRoleList;
        }
        String userRole = AuthUtil.getStringFromObject(servletRequest.getAttribute(Constants.USER_ROLE)).orElse(null);

        logger.info("\n\n\n userRole:{}", userRole);
        return AuthUtil.tokenize(userRole, ",");
    }

    private boolean isRolePermissionExemptClient(String clientId) {

        if (StringUtils.isBlank(clientId)) {
            return false;
        }

        logger.error(
                "authUtil.getUserRolePermissionExcludedClients():{}, clientId:{}, authUtil.getUserRolePermissionExcludedClients().contains(clientId):{}",
                authUtil.getUserRolePermissionExcludedClients(), clientId,
                authUtil.getUserRolePermissionExcludedClients().contains(clientId));
        List<String> excludedClients = authUtil.getUserRolePermissionExcludedClients();

        logger.error("clientId:{}, excludedClients:{}", clientId, excludedClients);

        return excludedClients != null && excludedClients.contains(clientId);
    }

    private void handleException(Exception ex, String errorCode) {
        if (ex instanceof WebApplicationException) {
            throw (WebApplicationException) ex;
        }
        if (ex instanceof VersionMismatchException) {
            logger.error("{} - {}", errorCode, ex.getMessage());
            ApiError error = new ApiError.ErrorBuilder()
                    .withCode(String.valueOf(Response.Status.CONFLICT.getStatusCode()))
                    .withMessage("User was modified concurrently, retry the request").build();
            throw new ClientErrorException(Response.status(Response.Status.CONFLICT).entity(error).build());
        }
        if (ex instanceof ApiApplicationException || ex instanceof InvalidAttributeException) {
            logger.error("{} - {}", errorCode, ex.getMessage(), ex);
            throwBadRequestException(errorCode, ex.getMessage());
        }
        logger.error("Exception for {} - ", errorCode, ex);
        throwInternalServerException(ex);
    }

    private boolean performUserRoleCheck(HttpServletRequest servletRequest) {
        logger.info("UserResource::performUserRoleCheck() ");

        boolean performCheck = false;
        // If user-role-permission validation is not enabled return
        if (!authUtil.isUserRolePermissionValidationEnabled()) {
            return performCheck;
        }

        String loggedInUserInum = this.getContextUserInum(servletRequest);
        String clientId = this.getContextClientId(servletRequest);
        logger.info(
                " UserResource::performUserRoleCheck() - loggedInUserInum:{}, clientId:{}, isRolePermissionExemptClient(clientId):{} ",
                loggedInUserInum, clientId, isRolePermissionExemptClient(clientId));

        // If user excluded from role-permission check then return
        if (StringUtils.isBlank(loggedInUserInum) || StringUtils.isBlank(clientId)
                || isRolePermissionExemptClient(clientId)) {
            return performCheck;
        }
        performCheck = true;
        logger.info(" UserResource::performUserRoleCheck - performCheck:{} ", performCheck);

        return performCheck;
    }
}