/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.as.client;

import com.google.common.collect.Maps;
import io.jans.as.client.client.AssertBuilder;
import io.jans.as.client.client.Asserter;
import io.jans.as.client.dev.HostnameVerifierType;
import io.jans.as.client.page.AbstractPage;
import io.jans.as.client.page.PageConfig;
import io.jans.as.client.par.ParClient;
import io.jans.as.client.par.ParRequest;
import io.jans.as.client.ssa.create.SsaCreateClient;
import io.jans.as.client.ssa.create.SsaCreateResponse;
import io.jans.as.client.ws.rs.Tester;
import io.jans.as.model.authorize.CodeVerifier;
import io.jans.as.model.common.GrantType;
import io.jans.as.model.common.ResponseMode;
import io.jans.as.model.common.ResponseType;
import io.jans.as.model.common.SubjectType;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.crypto.AuthCryptoProvider;
import io.jans.as.model.crypto.encryption.BlockEncryptionAlgorithm;
import io.jans.as.model.crypto.encryption.KeyEncryptionAlgorithm;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.error.IErrorType;
import io.jans.as.model.register.ApplicationType;
import io.jans.as.model.util.DateUtil;
import io.jans.util.StringHelper;
import io.jans.util.security.SecurityProviderUtility;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.client.CookieStore;
import org.apache.http.client.HttpClient;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.conn.ssl.TrustSelfSignedStrategy;
import org.apache.http.conn.ssl.TrustStrategy;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.client.LaxRedirectStrategy;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.ssl.SSLContextBuilder;
import org.apache.http.ssl.SSLContexts;
import org.htmlunit.javascript.SilentJavaScriptErrorListener;
import org.jboss.resteasy.client.jaxrs.ClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.engines.ApacheHttpClient43Engine;
import org.jetbrains.annotations.Nullable;
import org.json.JSONObject;
import org.openqa.selenium.*;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.htmlunit.HtmlUnitDriver;
import org.openqa.selenium.interactions.Actions;
import org.openqa.selenium.support.ui.FluentWait;
import org.openqa.selenium.support.ui.Wait;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.testng.ITestContext;
import org.testng.Reporter;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeSuite;
import org.testng.annotations.BeforeTest;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map.Entry;

import static org.testng.Assert.*;

public abstract class BaseTest {

    public static final boolean ENABLE_REDIRECT_TO_LOGIN_PAGE = StringHelper.toBoolean(System.getProperty("gluu.enable-redirect", "false"), false);

    protected HtmlUnitDriver driver;

    protected String authorizationEndpoint;
    protected String authorizationChallengeEndpoint;
    protected String authorizationPageEndpoint;
    protected String gluuConfigurationEndpoint;
    protected String tokenEndpoint;
    protected String tokenRevocationEndpoint;
    protected String statusListEndpoint;
    protected String accessEvaluationV1Endpoint;
    protected String attestationEndpoint;
    protected String attestationChallengeEndpoint;
    protected String userInfoEndpoint;
    protected String clientInfoEndpoint;
    protected String checkSessionIFrame;
    protected String endSessionEndpoint;
    protected String jwksUri;
    protected String archivedJwksUri;
    protected String registrationEndpoint;
    protected String globalTokenRevocationEndpoint;
    protected String configurationEndpoint;
    protected String introspectionEndpoint;
    protected String deviceAuthzEndpoint;
    protected String backchannelAuthenticationEndpoint;
    protected String parEndpoint;
    protected String ssaEndpoint;
    protected Map<String, List<String>> scopeToClaimsMapping;
    protected String issuer;
    protected String sharedKey;
    protected PrivateKey privateKey;

    protected Map<String, String> allTestKeys = Maps.newHashMap();

    private static final Map<String, String> PKCE_VERIFIER_BY_CHALLENGE = new ConcurrentHashMap<>();
    private static final Map<String, String> PKCE_VERIFIER_BY_CODE = new ConcurrentHashMap<>();

    // Form Interaction
    protected String loginFormUsername;
    protected String loginFormPassword;
    protected String loginFormLoginButton;
    protected String authorizeFormDoNotAllowButton;
    private String authorizeFormAllowButton;

    @AfterMethod
    public void tearDown() {
        privateKey = null;
        sharedKey = null;
    }

    public static boolean isJsonError(String str) {
        try {
            final JSONObject jsonObject = new JSONObject(str);
            return jsonObject.has("error");
        } catch (Exception e) {
            return false;
        }
    }

    public static String waitForPageSwitch(WebDriver driver, String previousUrl) {
        return AbstractPage.waitForPageSwitch(driver, previousUrl);
    }

    public static void showClient(BaseClient client) {
        ClientUtils.showClient(client);
    }

    public static void showClient(BaseClient client, CookieStore cookieStore) {
        ClientUtils.showClient(client, cookieStore);
    }

    public static void showClientUserAgent(BaseClient client) {
        ClientUtils.showClientUserAgent(client);
    }

    public static void assertErrorResponse(BaseResponseWithErrors p_response, IErrorType p_errorType) {
        assertEquals(p_response.getStatus(), 400, "Unexpected response code. Entity: " + p_response.getEntity());
        assertNotNull(p_response.getEntity(), "The entity is null");
        assertEquals(p_response.getErrorType(), p_errorType);
        assertTrue(StringUtils.isNotBlank(p_response.getErrorDescription()));
    }

    public static CloseableHttpClient createHttpClient() {
        return createHttpClient(HostnameVerifierType.DEFAULT);
    }

    public static CloseableHttpClient createHttpClient(HostnameVerifierType p_verifierType) {
        if (p_verifierType == HostnameVerifierType.ALLOW_ALL) {
            return HttpClients.custom()
                    .setDefaultRequestConfig(RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build())
                    .setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE).build();
        }

        return HttpClients.custom()
                .setDefaultRequestConfig(RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build())
                .build();
    }

    public static ClientHttpEngine clientEngine() throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException, UnrecoverableKeyException {
        return clientEngine(false);
    }

    public static ClientHttpEngine clientEngine(boolean trustAll) throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException, UnrecoverableKeyException {
        if (trustAll) {
            return new ApacheHttpClient43Engine(createAcceptSelfSignedCertificateClient());
        }
        return new ApacheHttpClient43Engine(createClient());
    }

    public static HttpClient createClient() {
        return createClient(null);
    }

    public static HttpClient createAcceptSelfSignedCertificateClient()
            throws KeyManagementException, NoSuchAlgorithmException, KeyStoreException {
        SSLConnectionSocketFactory connectionFactory = createAcceptSelfSignedSocketFactory();

        return createClient(connectionFactory);
    }

    private static HttpClient createClient(SSLConnectionSocketFactory connectionFactory) {
        PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager();
        HttpClientBuilder httClientBuilder = HttpClients.custom();
        if (connectionFactory != null) {
            httClientBuilder = httClientBuilder.setSSLSocketFactory(connectionFactory);
        }

        HttpClient httpClient = httClientBuilder
                .setDefaultRequestConfig(RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build())
                .setConnectionManager(cm).build();
        cm.setMaxTotal(200); // Increase max total connection to 200
        cm.setDefaultMaxPerRoute(20); // Increase default max connection per route to 20

        return httpClient;
    }

    private static SSLConnectionSocketFactory createAcceptSelfSignedSocketFactory()
            throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException {
        // Use the TrustSelfSignedStrategy to allow Self Signed Certificates
        SSLContext sslContext = SSLContextBuilder.create().loadTrustMaterial(new TrustSelfSignedStrategy()).build();

        // We can optionally disable hostname verification.
        // If you don't want to further weaken the security, you don't have to include this.
        HostnameVerifier allowAllHosts = new NoopHostnameVerifier();

        // Create an SSL Socket Factory to use the SSLContext with the trust self signed certificate strategy
        // and allow all hosts verifier.
        SSLConnectionSocketFactory connectionFactory = new SSLConnectionSocketFactory(sslContext, allowAllHosts);

        return connectionFactory;
    }

    public static CloseableHttpClient createHttpClientTrustAll()
            throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException, UnrecoverableKeyException {
        SSLContext sslContext = SSLContexts.custom().loadTrustMaterial(new TrustStrategy() {
            @Override
            public boolean isTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                return true;
            }
        }).build();
        SSLConnectionSocketFactory sslContextFactory = new SSLConnectionSocketFactory(sslContext);
        CloseableHttpClient httpclient = HttpClients.custom()
                .setDefaultRequestConfig(RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build())
                .setSSLSocketFactory(sslContextFactory)
                .setRedirectStrategy(new LaxRedirectStrategy()).build();

        return httpclient;
    }

    public static String randomUUID() {
        return UUID.randomUUID().toString();
    }

    public static void output(String str) {
        System.out.println(str); // switch to logger?
    }

    public static AbstractCryptoProvider createCryptoProviderWithAllowedNone() throws Exception {
        return new AuthCryptoProvider(null, null, null, false);
    }

    @BeforeSuite
    public void initTestSuite(ITestContext context) throws IOException {
        SecurityProviderUtility.installBCProvider();

        Reporter.log("Invoked init test suite method \n", true);

        String propertiesFile = context.getCurrentXmlTest().getParameter("propertiesFile");
        if (StringHelper.isEmpty(propertiesFile)) {
            propertiesFile = "target/test-classes/testng.properties";
        }

        FileInputStream conf = new FileInputStream(propertiesFile);
        Properties prop = new Properties();
        prop.load(conf);

        Map<String, String> parameters = new HashMap<>();
        for (Entry<Object, Object> entry : prop.entrySet()) {
            Object key = entry.getKey();
            Object value = entry.getValue();

            if (StringHelper.isEmptyString(key) || StringHelper.isEmptyString(value)) {
                continue;
            }
            parameters.put(key.toString(), value.toString());
        }

        // Overrided test paramters
        context.getSuite().getXmlSuite().setParameters(parameters);
    }

    public WebDriver getDriver() {
        return driver;
    }

    public String getAuthorizationEndpoint() {
        return authorizationEndpoint;
    }

    public void setAuthorizationEndpoint(String authorizationEndpoint) {
        this.authorizationEndpoint = authorizationEndpoint;
    }

    public String getAuthorizationChallengeEndpoint() {
        return authorizationChallengeEndpoint;
    }

    public void setAuthorizationChallengeEndpoint(String authorizationChallengeEndpoint) {
        this.authorizationChallengeEndpoint = authorizationChallengeEndpoint;
    }

    public String getStatusListEndpoint() {
        return statusListEndpoint;
    }

    public void setStatusListEndpoint(String statusListEndpoint) {
        this.statusListEndpoint = statusListEndpoint;
    }

    public String getAccessEvaluationV1Endpoint() {
        return accessEvaluationV1Endpoint;
    }

    public BaseTest setAccessEvaluationV1Endpoint(String accessEvaluationV1Endpoint) {
        this.accessEvaluationV1Endpoint = accessEvaluationV1Endpoint;
        return this;
    }

    public String getTokenEndpoint() {
        return tokenEndpoint;
    }

    public void setTokenEndpoint(String tokenEndpoint) {
        this.tokenEndpoint = tokenEndpoint;
    }

    public String getTokenRevocationEndpoint() {
        return tokenRevocationEndpoint;
    }

    public void setTokenRevocationEndpoint(String tokenRevocationEndpoint) {
        this.tokenRevocationEndpoint = tokenRevocationEndpoint;
    }

    public String getUserInfoEndpoint() {
        return userInfoEndpoint;
    }

    public void setUserInfoEndpoint(String userInfoEndpoint) {
        this.userInfoEndpoint = userInfoEndpoint;
    }

    public String getClientInfoEndpoint() {
        return clientInfoEndpoint;
    }

    public void setClientInfoEndpoint(String clientInfoEndpoint) {
        this.clientInfoEndpoint = clientInfoEndpoint;
    }

    public String getCheckSessionIFrame() {
        return checkSessionIFrame;
    }

    public void setCheckSessionIFrame(String checkSessionIFrame) {
        this.checkSessionIFrame = checkSessionIFrame;
    }

    public String getEndSessionEndpoint() {
        return endSessionEndpoint;
    }

    public void setEndSessionEndpoint(String endSessionEndpoint) {
        this.endSessionEndpoint = endSessionEndpoint;
    }

    public String getJwksUri() {
        return jwksUri;
    }

    public void setJwksUri(String jwksUri) {
        this.jwksUri = jwksUri;
    }

    public String getArchivedJwksUri() {
        return archivedJwksUri;
    }

    public void setArchivedJwksUri(String archivedJwksUri) {
        this.archivedJwksUri = archivedJwksUri;
    }

    public String getRegistrationEndpoint() {
        return registrationEndpoint;
    }

    public void setRegistrationEndpoint(String registrationEndpoint) {
        this.registrationEndpoint = registrationEndpoint;
    }

    public String getGlobalTokenRevocationEndpoint() {
        return globalTokenRevocationEndpoint;
    }

    public void setGlobalTokenRevocationEndpoint(String globalTokenRevocationEndpoint) {
        this.globalTokenRevocationEndpoint = globalTokenRevocationEndpoint;
    }

    public String getIntrospectionEndpoint() {
        return introspectionEndpoint;
    }

    public void setIntrospectionEndpoint(String p_introspectionEndpoint) {
        introspectionEndpoint = p_introspectionEndpoint;
    }

    public String getParEndpoint() {
        return parEndpoint;
    }

    public void setParEndpoint(String parEndpoint) {
        this.parEndpoint = parEndpoint;
    }

    public String getSsaEndpoint() {
        return ssaEndpoint;
    }

    public void setSsaEndpoint(String ssaEndpoint) {
        this.ssaEndpoint = ssaEndpoint;
    }

    public String getBackchannelAuthenticationEndpoint() {
        return backchannelAuthenticationEndpoint;
    }

    public void setBackchannelAuthenticationEndpoint(String backchannelAuthenticationEndpoint) {
        this.backchannelAuthenticationEndpoint = backchannelAuthenticationEndpoint;
    }

    public Map<String, List<String>> getScopeToClaimsMapping() {
        return scopeToClaimsMapping;
    }

    public void setScopeToClaimsMapping(Map<String, List<String>> p_scopeToClaimsMapping) {
        scopeToClaimsMapping = p_scopeToClaimsMapping;
    }

    public String getConfigurationEndpoint() {
        return configurationEndpoint;
    }

    public void setConfigurationEndpoint(String configurationEndpoint) {
        this.configurationEndpoint = configurationEndpoint;
    }

    public void startSelenium() {
        //System.setProperty("webdriver.chrome.driver", "/Users/JAVIER/tmp/chromedriver");
        //driver = new ChromeDriver();

        //driver = new SafariDriver();

        //driver = new FirefoxDriver();

        //driver = new InternetExplorerDriver();

        driver = createHtmlUnitDriver();
    }

    private static HtmlUnitDriver createHtmlUnitDriver() {
        HtmlUnitDriver htmlUnitDriver = new HtmlUnitDriver(true);
        // HtmlUnit's Rhino cannot parse ES6 (e.g. bootstrap.min.js) — script errors are expected,
        // so don't fail on them and don't log every exception to the console.
        // Pass -DlogJsErrors to keep the default listener and see the JS errors.
        htmlUnitDriver.getWebClient().getOptions().setThrowExceptionOnScriptError(false);
        if (System.getProperty("logJsErrors") == null) {
            htmlUnitDriver.getWebClient().setJavaScriptErrorListener(new SilentJavaScriptErrorListener());
        }
        return htmlUnitDriver;
    }

    public void stopSelenium() {
//        driver.close();
        driver.quit();
        driver = null;
    }

    /**
     * The authorization server authenticates the resource owner (via the user-agent)
     * and establishes whether the resource owner grants or denies the client's access request.
     */
    public AuthorizationResponse authenticateResourceOwnerAndGrantAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest, String userId, String userSecret) {
        return authenticateResourceOwnerAndGrantAccess(authorizeUrl, authorizationRequest, userId, userSecret, true);
    }

    /**
     * The authorization server authenticates the resource owner (via the user-agent)
     * and establishes whether the resource owner grants or denies the client's access request.
     */
    public AuthorizationResponse authenticateResourceOwnerAndGrantAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest, String userId, String userSecret, boolean cleanupCookies) {
        return authenticateResourceOwnerAndGrantAccess(authorizeUrl, authorizationRequest, userId, userSecret, cleanupCookies, true);
    }

    /**
     * The authorization server authenticates the resource owner (via the user-agent)
     * and establishes whether the resource owner grants or denies the client's access request.
     */
    public AuthorizationResponse authenticateResourceOwnerAndGrantAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest, String userId, String userSecret,
            boolean cleanupCookies, boolean useNewDriver) {
        return authenticateResourceOwnerAndGrantAccess(authorizeUrl, authorizationRequest, userId, userSecret, cleanupCookies, useNewDriver, 1);
    }

    /**
     * The authorization server authenticates the resource owner (via the user-agent)
     * and establishes whether the resource owner grants or denies the client's access request.
     */
    public AuthorizationResponse authenticateResourceOwnerAndGrantAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest, String userId, String userSecret,
            boolean cleanupCookies, boolean useNewDriver, int authzSteps) {
        WebDriver currentDriver = initWebDriver(useNewDriver, cleanupCookies);

        try {
            AuthorizeClient authorizeClient = processAuthentication(currentDriver, authorizeUrl, authorizationRequest,
                    userId, userSecret);

            int remainAuthzSteps = authzSteps;

            String authorizationResponseStr = null;
            do {
                authorizationResponseStr = acceptAuthorization(currentDriver, authorizationRequest.getRedirectUri());
                remainAuthzSteps--;
            } while (remainAuthzSteps >= 1);

            AuthorizationResponse authorizationResponse = buildAuthorizationResponse(authorizationRequest,
                    currentDriver, authorizeClient, authorizationResponseStr);
            return authorizationResponse;
        } finally {
            stopWebDriver(useNewDriver, currentDriver);
        }
    }

    protected WebDriver initWebDriver(boolean useNewDriver, boolean cleanupCookies) {
        // Allow to run test in multi thread mode
        HtmlUnitDriver currentDriver;
        if (useNewDriver) {
            currentDriver = createHtmlUnitDriver();
        } else {
            startSelenium();
            currentDriver = driver;
            if (cleanupCookies) {
                System.out.println("authenticateResourceOwnerAndGrantAccess: Cleaning cookies");
                deleteAllCookies();
            }
        }

        return currentDriver;
    }

    protected void stopWebDriver(boolean useNewDriver, WebDriver currentDriver) {
        if (useNewDriver) {
            currentDriver.close();
            currentDriver.quit();
        } else {
            stopSelenium();
        }
    }

    protected AuthorizeClient processAuthentication(WebDriver currentDriver, String authorizeUrl,
                                                    AuthorizationRequest authorizationRequest, String userId, String userSecret) {
        String authorizationRequestUrl = authorizationRequestUrl(authorizeUrl, authorizationRequest);

        AuthorizeClient authorizeClient = new AuthorizeClient(authorizeUrl);
        authorizeClient.setRequest(authorizationRequest);

        System.out.println("authenticateResourceOwnerAndGrantAccess: authorizationRequestUrl:" + authorizationRequestUrl);

        navigateToAuhorizationUrl(currentDriver, authorizationRequestUrl);
        if (userSecret != null) {
            final String previousUrl = currentDriver.getCurrentUrl();

            final String pageSource = currentDriver.getPageSource();
            if (isJsonError(pageSource)) {
                fail("JSON Error is returned: " + pageSource);
                return null;
            }

            WebElement loginButton = waitForRequredElementLoad(currentDriver, loginFormLoginButton, authorizationRequest.getRedirectUri());

            // login.xhtml's document.ready handler clears both credential fields (remember-me logic).
            // Wait until it has fired, otherwise it races with sendKeys below and the form is posted
            // with empty values ("Username or Password is missing." -> allow button never appears).
            waitForJQueryReady(currentDriver);

            if (userId != null) {
                setWebElementValue(currentDriver, loginFormUsername, userId);
            }

            setWebElementValue(currentDriver, loginFormPassword, userSecret);

            loginButton.click();

            if (ENABLE_REDIRECT_TO_LOGIN_PAGE) {
                waitForPageSwitch(currentDriver, previousUrl);
            }

            if (currentDriver.getPageSource().contains("Failed to authenticate.")) {
                fail("Failed to authenticate user");
            }
        }

        return authorizeClient;
    }

    private void setWebElementValue(WebDriver currentDriver, String elemnetId, String value) {
        WebElement webElement = currentDriver.findElement(By.id(elemnetId));
        webElement.sendKeys(value);

        int remainAttempts = 10;
        do {
            if (value.equals(webElement.getAttribute("value"))) {
                break;
            }

            ((JavascriptExecutor) currentDriver).executeScript("arguments[0].value='" + value + "';", webElement);

            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }

            remainAttempts--;
        } while (remainAttempts >= 1);
    }

    private static void waitForJQueryReady(WebDriver currentDriver) {
        try {
            JavascriptExecutor js = (JavascriptExecutor) currentDriver;
            // jQuery 3 fires ready callbacks asynchronously (Deferred), so jQuery.isReady === true
            // does NOT mean the page's ready handlers have already run. Register our own ready
            // callback instead: they run in registration order, so once ours has fired, the page's
            // field-clearing handler is guaranteed to be done.
            js.executeScript("window.__afterPageReady = false;"
                    + " if (window.jQuery) { jQuery(function() { window.__afterPageReady = true; }); }"
                    + " else { window.__afterPageReady = true; }");
            new FluentWait<>(currentDriver)
                    .withTimeout(Duration.ofSeconds(5))
                    .pollingEvery(Duration.ofMillis(100))
                    .until(d -> (Boolean) ((JavascriptExecutor) d)
                            .executeScript("return window.__afterPageReady === true;"));
        } catch (TimeoutException e) {
            // ready handler didn't fire in time — proceed, setWebElementValue's retry loop is the fallback
        }
    }

    private WebElement waitForRequredElementLoad(WebDriver currentDriver, String id, String redirectUri) {
        Wait<WebDriver> wait = new FluentWait<>(currentDriver)
                .withTimeout(Duration.ofSeconds(PageConfig.WAIT_OPERATION_TIMEOUT))
                .pollingEvery(Duration.ofMillis(500))
                .ignoring(NoSuchElementException.class);

        try {
            WebElement loginButton = wait.until(d -> {
                failIfRedirected(d, id, redirectUri);
                return d.findElement(By.id(id));
            });
            return loginButton;
        } catch (TimeoutException e) {
            System.out.println("PAGE URL: " + currentDriver.getCurrentUrl());
            System.out.println("PAGE SOURCE: ");
            System.out.println(currentDriver.getPageSource());
            throw e;
        }
    }

    private static void failIfRedirected(WebDriver currentDriver, String id, String redirectUri) {
        final String url = currentDriver.getCurrentUrl();
        if (StringUtils.isNotBlank(redirectUri) && url != null && url.startsWith(redirectUri)) {
            fail("Element '" + id + "' not available, redirected to: " + url);
        }
    }

    protected String acceptAuthorization(WebDriver currentDriver, String redirectUri) {
        String authorizationResponseStr = currentDriver.getCurrentUrl();

        if ((authorizationResponseStr.contains("code=") || authorizationResponseStr.contains("access_token=")) && !authorizationResponseStr.contains("user_code")) { // # gitleaks:allow
            return authorizationResponseStr;
        }

        // Check for authorization form if client has no persistent authorization
        if (!authorizationResponseStr.contains("#")) {
            final String pageSource = currentDriver.getPageSource();
            if (isJsonError(pageSource)) {
                fail("JSON Error is returned: " + pageSource);
                return null;
            }

            WebElement allowButton = waitForRequredElementLoad(currentDriver, authorizeFormAllowButton, redirectUri);

            // We have to use JavaScript because target is link with onclick
            JavascriptExecutor jse = (JavascriptExecutor) currentDriver;
            jse.executeScript("scroll(0, 1000)");

            String previousURL = currentDriver.getCurrentUrl();

            Actions actions = new Actions(currentDriver);
            actions.click(allowButton).perform();

            // The click starts a redirect chain (JSF postback -> restv1/authorize -> redirect_uri).
            // A plain waitForPageSwitch can return an intermediate hop, and re-navigating to it below
            // replays the request against already-consumed state (e.g. device flow answers
            // "Request already processed" and the URL never changes again).
            authorizationResponseStr = AbstractPage.waitForPageSwitchSettled(currentDriver, previousURL, redirectUri);

            if (redirectUri != null && !authorizationResponseStr.startsWith(redirectUri)) {
                navigateToAuhorizationUrl(currentDriver, authorizationResponseStr);
                authorizationResponseStr = waitForPageSwitch(currentDriver, authorizationResponseStr);
            }

            if (redirectUri == null && !authorizationResponseStr.contains("code=")) { // corner case for redirect_uri = null
                navigateToAuhorizationUrl(currentDriver, authorizationResponseStr);
                authorizationResponseStr = waitForPageSwitch(currentDriver, authorizationResponseStr);
            }
        } else {
            if (authorizationResponseStr.contains("code=") || authorizationResponseStr.contains("access_token=")) {
                return authorizationResponseStr;
            }
            fail("The authorization form was expected to be shown. authorizationResponseStr:" + authorizationResponseStr);
        }

        return authorizationResponseStr;
    }

    public String waitForPageSwitch(String previousUrl) {
        return waitForPageSwitch(driver, previousUrl);
    }

    protected AuthorizationResponse buildAuthorizationResponse(AuthorizationRequest authorizationRequest,
                                                               WebDriver currentDriver,
                                                               String authorizationResponseStr) {
        return buildAuthorizationResponse(authorizationRequest, currentDriver, null, authorizationResponseStr);
    }

    protected AuthorizationResponse buildAuthorizationResponse(AuthorizationRequest authorizationRequest,
                                                               WebDriver currentDriver, @Nullable AuthorizeClient authorizeClient,
                                                               String authorizationResponseStr) {
        final WebDriver.Options options = currentDriver.manage();
        Cookie sessionStateCookie = options.getCookieNamed("session_state");
        Cookie sessionIdCookie = options.getCookieNamed("session_id");

        if (sessionStateCookie != null) {
            System.out.println("authenticateResourceOwnerAndGrantAccess: sessionState:" + sessionStateCookie.getValue());
        }
        if (sessionIdCookie != null) {
            System.out.println("authenticateResourceOwnerAndGrantAccess: sessionId:" + sessionIdCookie.getValue());
        }

        AuthorizationResponse authorizationResponse = new AuthorizationResponse(authorizationResponseStr,
                sharedKey, privateKey, jwksUri);
        if (authorizationRequest.getRedirectUri() != null && authorizationRequest.getRedirectUri().equals(authorizationResponseStr)) {
            authorizationResponse.setResponseMode(authorizationRequest.getResponseMode());
        }
        if (authorizeClient != null) {
            authorizeClient.setResponse(authorizationResponse);
            showClientUserAgent(authorizeClient);
        }
        rememberCodeVerifier(authorizationRequest, authorizationResponse);

        return authorizationResponse;
    }

    public AuthorizationResponse authenticateResourceOwnerAndDenyAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest, String userId, String userSecret) {
        String authorizationRequestUrl = authorizationRequestUrl(authorizeUrl, authorizationRequest);

        AuthorizeClient authorizeClient = new AuthorizeClient(authorizeUrl);
        authorizeClient.setRequest(authorizationRequest);

        System.out.println("authenticateResourceOwnerAndDenyAccess: authorizationRequestUrl:" + authorizationRequestUrl);
        startSelenium();
        navigateToAuhorizationUrl(driver, authorizationRequestUrl);

        WebElement usernameElement = driver.findElement(By.id(loginFormUsername));
        WebElement passwordElement = driver.findElement(By.id(loginFormPassword));
        WebElement loginButton = driver.findElement(By.id(loginFormLoginButton));

        if (userId != null) {
            usernameElement.sendKeys(userId);
        }
        passwordElement.sendKeys(userSecret);

        String previousUrl = driver.getCurrentUrl();
        loginButton.click();

        if (ENABLE_REDIRECT_TO_LOGIN_PAGE) {
            waitForPageSwitch(driver, previousUrl);
        }

        String authorizationResponseStr = driver.getCurrentUrl();

        WebElement doNotAllowButton = driver.findElement(By.id(authorizeFormDoNotAllowButton));

        final String previousUrl2 = driver.getCurrentUrl();
        doNotAllowButton.click();
        waitForPageSwitch(driver, previousUrl2);

        authorizationResponseStr = driver.getCurrentUrl();

        Cookie sessionIdCookie = driver.manage().getCookieNamed("session_id");
        String sessionId = null;
        if (sessionIdCookie != null) {
            sessionId = sessionIdCookie.getValue();
        }
        System.out.println("authenticateResourceOwnerAndDenyAccess: sessionId:" + sessionId);

        stopSelenium();

        AuthorizationResponse authorizationResponse = new AuthorizationResponse(authorizationResponseStr);
        if (authorizationRequest.getRedirectUri() != null && authorizationRequest.getRedirectUri().equals(authorizationResponseStr)) {
            authorizationResponse.setResponseMode(ResponseMode.FORM_POST);
        }
        authorizationResponse.setSessionId(sessionId);
        authorizeClient.setResponse(authorizationResponse);
        showClientUserAgent(authorizeClient);
        rememberCodeVerifier(authorizationRequest, authorizationResponse);

        return authorizationResponse;
    }

    public AuthorizationResponse authorizationRequestAndGrantAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest) {
        String authorizationRequestUrl = authorizationRequestUrl(authorizeUrl, authorizationRequest);

        AuthorizeClient authorizeClient = new AuthorizeClient(authorizeUrl);
        authorizeClient.setRequest(authorizationRequest);

        System.out.println("authorizationRequestAndGrantAccess: authorizationRequestUrl:" + authorizationRequestUrl);
        startSelenium();
        navigateToAuhorizationUrl(driver, authorizationRequestUrl);

        String authorizationResponseStr = driver.getCurrentUrl();

        WebElement allowButton = driver.findElement(By.id(authorizeFormAllowButton));

        final String previousURL = driver.getCurrentUrl();
        allowButton.click();

        waitForPageSwitch(previousURL);

        authorizationResponseStr = driver.getCurrentUrl();

        if (!authorizationResponseStr.startsWith(authorizationRequest.getRedirectUri())) {
            navigateToAuhorizationUrl(driver, authorizationResponseStr);
            authorizationResponseStr = waitForPageSwitch(authorizationResponseStr);
        }

        Cookie sessionStateCookie = driver.manage().getCookieNamed("session_state");
        String sessionState = null;
        if (sessionStateCookie != null) {
            sessionState = sessionStateCookie.getValue();
        }
        System.out.println("authorizationRequestAndGrantAccess: sessionState:" + sessionState);

        stopSelenium();

        AuthorizationResponse authorizationResponse = new AuthorizationResponse(authorizationResponseStr);
        if (authorizationRequest.getRedirectUri() != null && authorizationRequest.getRedirectUri().equals(authorizationResponseStr)) {
            authorizationResponse.setResponseMode(ResponseMode.FORM_POST);
        }
        authorizeClient.setResponse(authorizationResponse);
        showClientUserAgent(authorizeClient);
        rememberCodeVerifier(authorizationRequest, authorizationResponse);

        return authorizationResponse;
    }

    public AuthorizationResponse authorizationRequestAndDenyAccess(
            String authorizeUrl, AuthorizationRequest authorizationRequest) {
        String authorizationRequestUrl = authorizationRequestUrl(authorizeUrl, authorizationRequest);

        AuthorizeClient authorizeClient = new AuthorizeClient(authorizeUrl);
        authorizeClient.setRequest(authorizationRequest);

        System.out.println("authorizationRequestAndDenyAccess: authorizationRequestUrl:" + authorizationRequestUrl);
        startSelenium();
        navigateToAuhorizationUrl(driver, authorizationRequestUrl);

        WebElement doNotAllowButton = driver.findElement(By.id(authorizeFormDoNotAllowButton));

        final String previousURL = driver.getCurrentUrl();
        doNotAllowButton.click();
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(1));
        wait.until((WebDriver d) -> (d.getCurrentUrl() != previousURL));

        String authorizationResponseStr = driver.getCurrentUrl();

        Cookie sessionStateCookie = driver.manage().getCookieNamed("session_state");
        String sessionState = null;
        if (sessionStateCookie != null) {
            sessionState = sessionStateCookie.getValue();
        }
        System.out.println("authorizationRequestAndDenyAccess: sessionState:" + sessionState);

        stopSelenium();

        AuthorizationResponse authorizationResponse = new AuthorizationResponse(authorizationResponseStr);
        if (authorizationRequest.getRedirectUri() != null && authorizationRequest.getRedirectUri().equals(authorizationResponseStr)) {
            authorizationResponse.setResponseMode(ResponseMode.FORM_POST);
        }
        authorizeClient.setResponse(authorizationResponse);
        showClientUserAgent(authorizeClient);
        rememberCodeVerifier(authorizationRequest, authorizationResponse);

        return authorizationResponse;
    }

    /**
     * The authorization server authenticates the resource owner (via the user-agent)
     * No authorization page.
     */
    public AuthorizationResponse authenticateResourceOwner(
            String authorizeUrl, AuthorizationRequest authorizationRequest, String userId, String userSecret, boolean cleanupCookies) {
        String authorizationRequestUrl = authorizationRequestUrl(authorizeUrl, authorizationRequest);

        AuthorizeClient authorizeClient = new AuthorizeClient(authorizeUrl);
        authorizeClient.setRequest(authorizationRequest);

        System.out.println("authenticateResourceOwner: authorizationRequestUrl:" + authorizationRequestUrl);
        startSelenium();
        if (cleanupCookies) {
            System.out.println("authenticateResourceOwner: Cleaning cookies");
            deleteAllCookies();
        }

        navigateToAuhorizationUrl(driver, authorizationRequestUrl);

        if (userSecret != null) {
            if (userId != null) {
                WebElement usernameElement = driver.findElement(By.id(loginFormUsername));
                usernameElement.sendKeys(userId);
            }

            WebElement passwordElement = driver.findElement(By.id(loginFormPassword));
            passwordElement.sendKeys(userSecret);

            WebElement loginButton = driver.findElement(By.id(loginFormLoginButton));

            loginButton.click();

            navigateToAuhorizationUrl(driver, driver.getCurrentUrl());

            new WebDriverWait(driver, Duration.ofSeconds(PageConfig.WAIT_OPERATION_TIMEOUT))
                    .until(webDriver -> !webDriver.getCurrentUrl().contains("/authorize"));
        }

        String authorizationResponseStr = driver.getCurrentUrl();

        Cookie sessionStateCookie = driver.manage().getCookieNamed("session_state");
        String sessionState = null;
        if (sessionStateCookie != null) {
            sessionState = sessionStateCookie.getValue();
        }
        System.out.println("authenticateResourceOwner: sessionState:" + sessionState + ", url:" + authorizationResponseStr);

        stopSelenium();

        AuthorizationResponse authorizationResponse = new AuthorizationResponse(authorizationResponseStr);
        if (authorizationRequest.getRedirectUri() != null && authorizationRequest.getRedirectUri().equals(authorizationResponseStr)) {
            authorizationResponse.setResponseMode(ResponseMode.FORM_POST);
        }
        authorizeClient.setResponse(authorizationResponse);
        showClientUserAgent(authorizeClient);
        rememberCodeVerifier(authorizationRequest, authorizationResponse);

        return authorizationResponse;
    }

    /**
     * Try to open login form (via the user-agent)
     */
    public String waitForResourceOwnerAndGrantLoginForm(
            String authorizeUrl, AuthorizationRequest authorizationRequest, boolean cleanupCookies) {
        String authorizationRequestUrl = authorizationRequestUrl(authorizeUrl, authorizationRequest);

        AuthorizeClient authorizeClient = new AuthorizeClient(authorizeUrl);
        authorizeClient.setRequest(authorizationRequest);

        System.out.println("waitForResourceOwnerAndGrantLoginForm: authorizationRequestUrl:" + authorizationRequestUrl);
        startSelenium();
        if (cleanupCookies) {
            System.out.println("waitForResourceOwnerAndGrantLoginForm: Cleaning cookies");
            deleteAllCookies();
        }
        navigateToAuhorizationUrl(driver, authorizationRequestUrl);

        WebElement usernameElement = driver.findElement(By.id(loginFormUsername));
        WebElement passwordElement = driver.findElement(By.id(loginFormPassword));
        WebElement loginButton = driver.findElement(By.id(loginFormLoginButton));

        if ((usernameElement == null) || (passwordElement == null) || (loginButton == null)) {
            return null;
        }

        Cookie sessionStateCookie = driver.manage().getCookieNamed("session_state");
        String sessionState = null;
        if (sessionStateCookie != null) {
            sessionState = sessionStateCookie.getValue();
        }
        System.out.println("waitForResourceOwnerAndGrantLoginForm: sessionState:" + sessionState);

        stopSelenium();

        showClientUserAgent(authorizeClient);

        return sessionState;
    }

    /**
     * Try to open login form (via the user-agent)
     */
    public String waitForResourceOwnerAndGrantLoginForm(
            String authorizeUrl, AuthorizationRequest authorizationRequest) {
        return waitForResourceOwnerAndGrantLoginForm(authorizeUrl, authorizationRequest, true);
    }

    private void deleteAllCookies() {
        try {
            driver.manage().deleteAllCookies();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @BeforeTest
    public void discovery(ITestContext context) throws Exception {
        // Load Form Interaction
        loginFormUsername = context.getCurrentXmlTest().getParameter("loginFormUsername");
        loginFormPassword = context.getCurrentXmlTest().getParameter("loginFormPassword");
        loginFormLoginButton = context.getCurrentXmlTest().getParameter("loginFormLoginButton");
        authorizeFormAllowButton = context.getCurrentXmlTest().getParameter("authorizeFormAllowButton");
        authorizeFormDoNotAllowButton = context.getCurrentXmlTest().getParameter("authorizeFormDoNotAllowButton");
        allTestKeys = Maps.newHashMap(context.getCurrentXmlTest().getAllParameters());

        String resource = context.getCurrentXmlTest().getParameter("swdResource");

        if (StringUtils.isNotBlank(resource)) {

            showTitle("OpenID Connect Discovery");

            OpenIdConnectDiscoveryClient openIdConnectDiscoveryClient = new OpenIdConnectDiscoveryClient(resource);
            OpenIdConnectDiscoveryResponse openIdConnectDiscoveryResponse = openIdConnectDiscoveryClient.exec(clientEngine(true));

            showClient(openIdConnectDiscoveryClient);
            assertEquals(openIdConnectDiscoveryResponse.getStatus(), 200, "Unexpected response code");
            assertNotNull(openIdConnectDiscoveryResponse.getSubject());
            assertTrue(openIdConnectDiscoveryResponse.getLinks().size() > 0);

            configurationEndpoint = openIdConnectDiscoveryResponse.getLinks().get(0).getHref() +
                    "/.well-known/openid-configuration";

            System.out.println("OpenID Connect Configuration");

            OpenIdConfigurationClient client = new OpenIdConfigurationClient(configurationEndpoint);
            client.setExecutor(clientEngine(true));
            OpenIdConfigurationResponse response = client.execOpenIdConfiguration();

            showClient(client);
            Asserter.assertOpenIdConfigurationResponse(response);

            authorizationEndpoint = response.getAuthorizationEndpoint();
            authorizationChallengeEndpoint = response.getAuthorizationChallengeEndpoint();
            statusListEndpoint = response.getStatusListEndpoint();
            accessEvaluationV1Endpoint = response.getAccessEvaluationV1Endpoint();
            attestationEndpoint = response.getAttestationEndpoint();
            attestationChallengeEndpoint = response.getAttestationChallengeEndpoint();
            tokenEndpoint = response.getTokenEndpoint();
            tokenRevocationEndpoint = response.getRevocationEndpoint();
            userInfoEndpoint = response.getUserInfoEndpoint();
            clientInfoEndpoint = response.getClientInfoEndpoint();
            checkSessionIFrame = response.getCheckSessionIFrame();
            endSessionEndpoint = response.getEndSessionEndpoint();
            jwksUri = response.getJwksUri();
            archivedJwksUri = response.getArchivedJwksUri();
            registrationEndpoint = response.getRegistrationEndpoint();
            globalTokenRevocationEndpoint = response.getGlobalTokenRevocationEndpoint();
            introspectionEndpoint = response.getIntrospectionEndpoint();
            parEndpoint = response.getParEndpoint();
            deviceAuthzEndpoint = response.getDeviceAuthzEndpoint();
            backchannelAuthenticationEndpoint = response.getBackchannelAuthenticationEndpoint();
            scopeToClaimsMapping = response.getScopeToClaimsMapping();
            gluuConfigurationEndpoint = determineGluuConfigurationEndpoint(openIdConnectDiscoveryResponse.getLinks().get(0).getHref());
            issuer = response.getIssuer();
            ssaEndpoint = response.getSsaEndpoint();
        } else {
            showTitle("Loading configuration endpoints from properties file");

            authorizationEndpoint = context.getCurrentXmlTest().getParameter("authorizationEndpoint");
            authorizationChallengeEndpoint = context.getCurrentXmlTest().getParameter("authorizationChallengeEndpoint");
            statusListEndpoint = context.getCurrentXmlTest().getParameter("statusListEndpoint");
            accessEvaluationV1Endpoint = context.getCurrentXmlTest().getParameter("accessEvaluationV1Endpoint");
            attestationEndpoint = context.getCurrentXmlTest().getParameter("attestationEndpoint");
            attestationChallengeEndpoint = context.getCurrentXmlTest().getParameter("attestationChallengeEndpoint");
            tokenEndpoint = context.getCurrentXmlTest().getParameter("tokenEndpoint");
            tokenRevocationEndpoint = context.getCurrentXmlTest().getParameter("tokenRevocationEndpoint");
            userInfoEndpoint = context.getCurrentXmlTest().getParameter("userInfoEndpoint");
            clientInfoEndpoint = context.getCurrentXmlTest().getParameter("clientInfoEndpoint");
            checkSessionIFrame = context.getCurrentXmlTest().getParameter("checkSessionIFrame");
            endSessionEndpoint = context.getCurrentXmlTest().getParameter("endSessionEndpoint");
            jwksUri = context.getCurrentXmlTest().getParameter("jwksUri");
            archivedJwksUri = context.getCurrentXmlTest().getParameter("archivedJwksUri");
            registrationEndpoint = context.getCurrentXmlTest().getParameter("registrationEndpoint");
            globalTokenRevocationEndpoint = context.getCurrentXmlTest().getParameter("globalTokenRevocationEndpoint");
            configurationEndpoint = context.getCurrentXmlTest().getParameter("configurationEndpoint");
            introspectionEndpoint = context.getCurrentXmlTest().getParameter("introspectionEndpoint");
            parEndpoint = context.getCurrentXmlTest().getParameter("parEndpoint");
            backchannelAuthenticationEndpoint = context.getCurrentXmlTest().getParameter("backchannelAuthenticationEndpoint");
            scopeToClaimsMapping = new HashMap<String, List<String>>();
            issuer = context.getCurrentXmlTest().getParameter("issuer");
            ssaEndpoint = context.getCurrentXmlTest().getParameter("ssaEndpoint");
        }

        authorizationPageEndpoint = determineAuthorizationPageEndpoint(authorizationEndpoint);
    }

    private String determineAuthorizationPageEndpoint(String authorizationEndpoint) {
        return authorizationEndpoint.replace("/restv1/authorize.htm", "/authorize");
    }

    private String determineGluuConfigurationEndpoint(String host) {
        return host + "/jans-auth/restv1/gluu-configuration";
    }

    public void showTitle(String title) {
        String testTitle = "TEST: " + title;

        System.out.println("#######################################################");
        System.out.println(testTitle);
        System.out.println("#######################################################");
    }

    protected String authorizationRequestUrl(String authorizeUrl, AuthorizationRequest authorizationRequest) {
        ensurePkce(authorizationRequest);
        return authorizeUrl + "?" + authorizationRequest.getQueryString();
    }

    protected AuthorizationResponse execAuthorize(AuthorizeClient authorizeClient) {
        ensurePkce(authorizeClient.getRequest());
        AuthorizationResponse authorizationResponse = authorizeClient.exec();
        rememberCodeVerifier(authorizeClient.getRequest(), authorizationResponse);
        return authorizationResponse;
    }

    private static void ensurePkce(AuthorizationRequest authorizationRequest) {
        if (StringUtils.isBlank(authorizationRequest.getCodeChallenge()) && StringUtils.isBlank(authorizationRequest.getRequestUri())) {
            CodeVerifier verifier = authorizationRequest.generateAndSetCodeChallengeWithMethod();
            PKCE_VERIFIER_BY_CHALLENGE.put(authorizationRequest.getCodeChallenge(), verifier.getCodeVerifier());
        }
    }

    private static void rememberCodeVerifier(AuthorizationRequest authorizationRequest, AuthorizationResponse authorizationResponse) {
        if (authorizationRequest.getCodeChallenge() == null || authorizationResponse.getCode() == null) {
            return;
        }
        String verifier = PKCE_VERIFIER_BY_CHALLENGE.get(authorizationRequest.getCodeChallenge());
        if (verifier != null) {
            PKCE_VERIFIER_BY_CODE.put(authorizationResponse.getCode(), verifier);
        }
    }

    public static String codeVerifier(String code) {
        return code != null ? PKCE_VERIFIER_BY_CODE.get(code) : null;
    }

    public static void applyCodeVerifier(TokenRequest tokenRequest) {
        if (StringUtils.isBlank(tokenRequest.getCodeVerifier())) {
            String verifier = codeVerifier(tokenRequest.getCode());
            if (verifier != null) {
                tokenRequest.setCodeVerifier(verifier);
            }
        }
    }

    protected void navigateToAuhorizationUrl(WebDriver driver, String authorizationRequestUrl) {
        driver.navigate().to(URLDecoder.decode(authorizationRequestUrl, StandardCharsets.UTF_8));
    }

    private ClientHttpEngine getClientExecutor() throws UnrecoverableKeyException, NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
        return clientEngine(true);
    }

    protected RegisterClient newRegisterClient(RegisterRequest request) {
        try {
            final RegisterClient client = new RegisterClient(registrationEndpoint);
            client.setRequest(request);
            client.setExecutor(getClientExecutor());
            return client;
        } catch (Exception e) {
            throw new AssertionError("Failed to create register client");
        }
    }

    protected ParClient newParClient(ParRequest request) {
        try {
            final ParClient client = new ParClient(parEndpoint);
            client.setRequest(request);
            client.setExecutor(getClientExecutor());
            return client;
        } catch (Exception e) {
            throw new AssertionError("Failed to create par client");
        }
    }

    protected UserInfoClient newUserInfoClient(UserInfoRequest request) {
        try {
            final UserInfoClient client = new UserInfoClient(userInfoEndpoint);
            client.setRequest(request);
            client.setExecutor(getClientExecutor());
            return client;
        } catch (Exception e) {
            throw new AssertionError("Failed to create userinfo client");
        }
    }

    protected UserInfoResponse requestUserInfo(String accessToken) {
        try {
            final UserInfoClient client = new UserInfoClient(userInfoEndpoint);
            client.setExecutor(getClientExecutor());
            final UserInfoResponse userInfoResponse = client.execUserInfo(accessToken);
            showClient(client);
            return userInfoResponse;
        } catch (Exception e) {
            throw new AssertionError("Failed to request userinfo");
        }
    }

    protected AuthorizeClient newAuthorizeClient(AuthorizationRequest request) {
        try {
            final AuthorizeClient client = new AuthorizeClient(authorizationEndpoint);
            client.setRequest(request);
            client.setExecutor(getClientExecutor());
            return client;
        } catch (Exception e) {
            throw new AssertionError("Failed to create authorize client");
        }
    }

    protected TokenClient newTokenClient(TokenRequest request) {
        try {
            final TokenClient client = new TokenClient(tokenEndpoint);
            client.setRequest(request);
            client.setExecutor(getClientExecutor());
            return client;
        } catch (Exception e) {
            throw new AssertionError("Failed to create token client");
        }
    }

    protected PageConfig newPageConfig(WebDriver driver) {
        PageConfig config = new PageConfig(driver);
        config.getTestKeys().putAll(allTestKeys);
        return config;
    }

    public RegisterResponse registerClient(final String redirectUris, List<ResponseType> responseTypes, List<String> scopes, String sectorIdentifierUri) {
        RegisterRequest registerRequest = new RegisterRequest(ApplicationType.WEB, "jans test app",
                io.jans.as.model.util.StringUtils.spaceSeparatedToList(redirectUris));
        registerRequest.setResponseTypes(responseTypes);
        registerRequest.setScope(scopes);
        registerRequest.setSubjectType(SubjectType.PAIRWISE);
        registerRequest.setSectorIdentifierUri(sectorIdentifierUri);

        RegisterClient registerClient = newRegisterClient(registerRequest);
        RegisterResponse registerResponse = registerClient.exec();

        showClient(registerClient);
        AssertBuilder.registerResponse(registerResponse).created().check();
        return registerResponse;
    }

    public RegisterResponse registerClient(final String redirectUris, List<ResponseType> responseTypes, List<GrantType> grantTypes, List<String> scopes, String sectorIdentifierUri) {
        RegisterRequest registerRequest = new RegisterRequest(ApplicationType.WEB, "jans test app",
                io.jans.as.model.util.StringUtils.spaceSeparatedToList(redirectUris));
        registerRequest.setResponseTypes(responseTypes);
        registerRequest.setScope(scopes);
        registerRequest.setGrantTypes(grantTypes);
        registerRequest.setSubjectType(SubjectType.PAIRWISE);
        registerRequest.setSectorIdentifierUri(sectorIdentifierUri);

        RegisterClient registerClient = newRegisterClient(registerRequest);
        RegisterResponse registerResponse = registerClient.exec();

        showClient(registerClient);
        AssertBuilder.registerResponse(registerResponse).created().check();
        return registerResponse;
    }

    public RegisterResponse registerClient(
            final String redirectUris, final List<ResponseType> responseTypes, final String sectorIdentifierUri,
            final String clientJwksUri, final SignatureAlgorithm signatureAlgorithm,
            final KeyEncryptionAlgorithm keyEncryptionAlgorithm, final BlockEncryptionAlgorithm blockEncryptionAlgorithm) {
        RegisterRequest registerRequest = new RegisterRequest(ApplicationType.WEB, "jans test app",
                io.jans.as.model.util.StringUtils.spaceSeparatedToList(redirectUris));
        registerRequest.setResponseTypes(responseTypes);
        registerRequest.setSectorIdentifierUri(sectorIdentifierUri);
        registerRequest.setJwksUri(clientJwksUri);
        registerRequest.setAuthorizationSignedResponseAlg(signatureAlgorithm);
        registerRequest.setAuthorizationEncryptedResponseAlg(keyEncryptionAlgorithm);
        registerRequest.setAuthorizationEncryptedResponseEnc(blockEncryptionAlgorithm);
        registerRequest.setRequestObjectSigningAlg(signatureAlgorithm);
        registerRequest.setRequestObjectEncryptionAlg(keyEncryptionAlgorithm);
        registerRequest.setRequestObjectEncryptionEnc(blockEncryptionAlgorithm);
        registerRequest.setUserInfoSignedResponseAlg(signatureAlgorithm);
        registerRequest.setUserInfoEncryptedResponseAlg(keyEncryptionAlgorithm);
        registerRequest.setUserInfoEncryptedResponseEnc(blockEncryptionAlgorithm);
        registerRequest.setScope(Tester.standardScopes);

        RegisterClient registerClient = new RegisterClient(registrationEndpoint);
        registerClient.setRequest(registerRequest);
        RegisterResponse registerResponse = registerClient.exec();

        showClient(registerClient);
        AssertBuilder.registerResponse(registerResponse).created().check();

        return registerResponse;
    }

    public RegisterResponse registerClientWithJwks(
            final String redirectUris, final List<ResponseType> responseTypes, final String sectorIdentifierUri,
            final SignatureAlgorithm signatureAlgorithm,
            final KeyEncryptionAlgorithm keyEncryptionAlgorithm, final BlockEncryptionAlgorithm blockEncryptionAlgorithm) {
        TestCryptoContext cryptoContext = TestCryptoContext.getInstance();

        RegisterRequest registerRequest = new RegisterRequest(ApplicationType.WEB, "jans test app",
                io.jans.as.model.util.StringUtils.spaceSeparatedToList(redirectUris));
        registerRequest.setResponseTypes(responseTypes);
        registerRequest.setSectorIdentifierUri(sectorIdentifierUri);
        registerRequest.setAuthorizationSignedResponseAlg(signatureAlgorithm);
        registerRequest.setAuthorizationEncryptedResponseAlg(keyEncryptionAlgorithm);
        registerRequest.setAuthorizationEncryptedResponseEnc(blockEncryptionAlgorithm);
        registerRequest.setRequestObjectSigningAlg(signatureAlgorithm);
        registerRequest.setRequestObjectEncryptionAlg(keyEncryptionAlgorithm);
        registerRequest.setRequestObjectEncryptionEnc(blockEncryptionAlgorithm);
        registerRequest.setUserInfoSignedResponseAlg(signatureAlgorithm);
        registerRequest.setUserInfoEncryptedResponseAlg(keyEncryptionAlgorithm);
        registerRequest.setUserInfoEncryptedResponseEnc(blockEncryptionAlgorithm);
        registerRequest.setScope(Tester.standardScopes);
        registerRequest.setJwks(cryptoContext.getJwksAsString());

        RegisterClient registerClient = new RegisterClient(registrationEndpoint);
        registerClient.setRequest(registerRequest);
        RegisterResponse registerResponse = registerClient.exec();

        showClient(registerClient);
        AssertBuilder.registerResponse(registerResponse).created().check();

        return registerResponse;
    }

    public RegisterResponse registerClient(final String redirectUris, final List<ResponseType> responseTypes,
                                           final List<GrantType> grantTypes, final String sectorIdentifierUri, final String clientJwksUri,
                                           final SignatureAlgorithm signatureAlgorithm, final KeyEncryptionAlgorithm keyEncryptionAlgorithm,
                                           final BlockEncryptionAlgorithm blockEncryptionAlgorithm) {
        RegisterRequest registerRequest = new RegisterRequest(ApplicationType.WEB, "jans test app",
                io.jans.as.model.util.StringUtils.spaceSeparatedToList(redirectUris));
        registerRequest.setResponseTypes(responseTypes);
        registerRequest.setGrantTypes(grantTypes);
        registerRequest.setSectorIdentifierUri(sectorIdentifierUri);
        registerRequest.setJwksUri(clientJwksUri);
        registerRequest.setAuthorizationSignedResponseAlg(signatureAlgorithm);
        registerRequest.setAuthorizationEncryptedResponseAlg(keyEncryptionAlgorithm);
        registerRequest.setAuthorizationEncryptedResponseEnc(blockEncryptionAlgorithm);
        registerRequest.setRequestObjectSigningAlg(signatureAlgorithm);
        registerRequest.setRequestObjectEncryptionAlg(keyEncryptionAlgorithm);
        registerRequest.setRequestObjectEncryptionEnc(blockEncryptionAlgorithm);
        registerRequest.setUserInfoSignedResponseAlg(signatureAlgorithm);
        registerRequest.setUserInfoEncryptedResponseAlg(keyEncryptionAlgorithm);
        registerRequest.setUserInfoEncryptedResponseEnc(blockEncryptionAlgorithm);

        RegisterClient registerClient = new RegisterClient(registrationEndpoint);
        registerClient.setRequest(registerRequest);
        RegisterResponse registerResponse = registerClient.exec();

        showClient(registerClient);
        AssertBuilder.registerResponse(registerResponse).created().check();

        return registerResponse;
    }

    public AuthorizationResponse authorizationRequest(
            final List<ResponseType> responseTypes, final ResponseMode responseMode, final ResponseMode expectedResponseMode,
            final String clientId, final List<String> scopes, final String redirectUri, final String nonce, final String state,
            final String userId, final String userSecret) {
        AuthorizationRequest authorizationRequest = new AuthorizationRequest(responseTypes, clientId, scopes, redirectUri, nonce);
        authorizationRequest.setResponseMode(responseMode);
        authorizationRequest.setState(state);

        return authorizationRequest(authorizationRequest, expectedResponseMode, userId, userSecret);
    }

    public AuthorizationResponse authorizationRequest(
            final AuthorizationRequest authorizationRequest, final ResponseMode expectedResponseMode,
            final String userId, final String userSecret) {
        AuthorizationResponse authorizationResponse = authenticateResourceOwnerAndGrantAccess(
                authorizationEndpoint, authorizationRequest, userId, userSecret);

        if (expectedResponseMode != null) {
            assertEquals(authorizationResponse.getResponseMode(), expectedResponseMode);
        } else {
            assertEquals(authorizationResponse.getResponseMode(), authorizationRequest.getResponseMode());
        }
        assertNotNull(authorizationResponse.getLocation());
        assertNotNull(authorizationResponse.getResponse());
        assertNotNull(authorizationResponse.getIssuer());
        assertNotNull(authorizationResponse.getAudience());
        assertNotNull(authorizationResponse.getExp());
        assertNotNull(authorizationResponse.getState());

        if (authorizationRequest.getResponseTypes().contains(ResponseType.CODE)) {
            assertNotNull(authorizationResponse.getCode());
        }
        if (authorizationRequest.getResponseTypes().contains(ResponseType.TOKEN)) {
            assertNotNull(authorizationResponse.getAccessToken());
            assertNotNull(authorizationResponse.getTokenType());
            assertNotNull(authorizationResponse.getExpiresIn());
        }
        if (authorizationRequest.getResponseTypes().contains(ResponseType.ID_TOKEN)) {
            assertNotNull(authorizationResponse.getIdToken());
        }

        return authorizationResponse;
    }

    public TokenResponse tokenClientCredentialsGrant(String scope, String clientId, String clientSecret) {
        TokenClient tokenClient = new TokenClient(tokenEndpoint);
        TokenResponse tokenResponse = tokenClient.execClientCredentialsGrant(scope, clientId, clientSecret);
        showClient(tokenClient);
        AssertBuilder.tokenResponse(tokenResponse).ok().check();
        return tokenResponse;
    }

    public SsaCreateResponse createSsaWithDefaultValues(String accessToken, String orgId, Long expiration, Boolean oneTimeUse) {
        String orgIdAux = orgId != null ? orgId : "org-id-test";
        String descriptionAux = "test description";
        String softwareIdAux = "gluu-scan-api";
        Long expirationAux;
        if (expiration == null) {
            Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            calendar.add(Calendar.HOUR, 24);
            expirationAux = DateUtil.dateToUnixEpoch(calendar.getTime());
        } else {
            expirationAux = expiration;
        }
        List<String> softwareRolesAux = Collections.singletonList("password");
        List<String> grantTypesAux = Collections.singletonList("client_credentials");
        return createSsa(accessToken, orgIdAux, expirationAux, descriptionAux, softwareIdAux, softwareRolesAux,
                grantTypesAux, oneTimeUse, !Boolean.TRUE.equals(oneTimeUse), 86400);
    }

    public SsaCreateResponse createSsa(String accessToken, String orgId, Long expiration, String description,
                                       String softwareId, List<String> softwareRoles, List<String> grantTypes,
                                       Boolean oneTimeUse, Boolean rotateSsa, Integer lifetime) {
        SsaCreateClient ssaCreateClient = new SsaCreateClient(ssaEndpoint);
        SsaCreateResponse response = ssaCreateClient.execSsaCreate(accessToken, orgId, expiration, description, softwareId,
                softwareRoles, grantTypes, oneTimeUse, rotateSsa, lifetime);
        showClient(ssaCreateClient);
        AssertBuilder.ssaCreate(ssaCreateClient.getRequest(), response);
        return response;
    }
}
