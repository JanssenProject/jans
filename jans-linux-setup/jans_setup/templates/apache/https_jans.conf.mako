<VirtualHost  *:80>
    ServerName ${hostname}
    Redirect  / https://${hostname}/
    DocumentRoot "${server_root}"
</VirtualHost>

<VirtualHost *:443>
    DocumentRoot "${server_root}"
    ServerName ${hostname}:443

    LogLevel warn
    % if context.get('install_jans_lock') in ('true', True):
    Protocols h2 http/1.1
    % endif

    SSLEngine on
    # If this is using options file from letsencrypt, the below changes should be applied there as well
    # Example is: Include /etc/letsencrypt/options-ssl-apache.conf
    # SSLProtocol -all +TLSv1.1 +TLSv1.2
    # SSLCipherSuite ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-SHA384:ECDHE-ECDSA-AES256-SHA384:DHE-RSA-AES256-GCM-SHA384:DHE-RSA-AES256-SHA256:ECDHE-RSA-AES256-SHA:ECDHE-ECDSA-AES256-SHA:DHE-DSS-AES256-SHA:DHE-RSA-AES256-SHA:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES128-GCM-SHA256:DHE-RSA-AES128-GCM-SHA256:DHE-DSS-AES128-GCM-SHA256:ECDHE-RSA-AES128-SHA256:ECDHE-ECDSA-AES128-SHA256:DHE-RSA-AES128-SHA256:DHE-DSS-AES128-SHA256:ECDHE-RSA-AES128-SHA:ECDHE-ECDSA-AES128-SHA:DHE-RSA-AES128-SHA:!aNULL:!eNULL:!EXPORT:!DES:!RC4:!3DES:!MD5:!PSK
    SSLProtocol -all +TLSv1.2
    SSLCipherSuite ECDHE-RSA-AES256-GCM-SHA384:ECDHE-RSA-AES128-GCM-SHA256:DHE-RSA-AES256-GCM-SHA384:DHE-RSA-AES128-GCM-SHA256
    SSLHonorCipherOrder On
    SSLCertificateFile ${httpdCertFn}
    SSLCertificateKeyFile ${httpdKeyFn}

    # SetEnv proxy-nokeepalive 1
    SetEnv proxy-initial-not-pooled 1
    Timeout 60
    ProxyTimeout 60
    # Security headers

    # Header always append X-Frame-Options SAMEORIGIN
    Header always set X-Xss-Protection "1; mode=block"
    Header always set X-Content-Type-Options nosniff
    # Header always set Content-Security-Policy "default-src 'self' 'unsafe-inline' https://${hostname}"
    Header always set Strict-Transport-Security "max-age=31536000; includeSubDomains"

    SetEnvIf User-Agent ".*MSIE.*" nokeepalive ssl-unclean-shutdown downgrade-1.0 force-response-1.0

    # Unset X-ClientCert to make sure that we not get certificate in request
    RequestHeader unset X-ClientCert
    RequestHeader unset X-Forwarded-Client-Cert
    RequestHeader unset X-Forwarded-Tls-Client-Cert

    # Turn off support for true Proxy behaviour as we are acting as a transparent proxy
    ProxyRequests Off
 
    # Turn off VIA header as we know where the requests are proxied
    ProxyVia Off

    # Turn on Host header preservation so that the servlet container
    # can write links with the correct host and rewriting can be avoided.
    ProxyPreserveHost On

    # Preserve the scheme when proxying the request to Jetty
    RequestHeader set X-Forwarded-Proto "https" env=HTTPS

    Header unset ETag
    FileETag None

    # Set the permissions for the proxy
    <Proxy *>
        AddDefaultCharset off
        Order deny,allow
        Allow from all
    </Proxy>

    <Location /jans-scim>
        Header edit Set-Cookie ^((?!opbs|session_state).*)$ $1;HttpOnly
        ProxyPass http://localhost:8087/jans-scim retry=5 connectiontimeout=60 timeout=60
        Order deny,allow
        Allow from all
    </Location>

    <Location /jans-fido2>
        Header edit Set-Cookie ^((?!opbs|session_state).*)$ $1;HttpOnly
        ProxyPass http://localhost:8073/jans-fido2 retry=5 connectiontimeout=60 timeout=60
        Order deny,allow
        Allow from all
    </Location>

    <Location /jans-auth>
        Header edit Set-Cookie ^((?!opbs|session_state).*)$ $1;HttpOnly
        ProxyPass http://localhost:${jans_auth_port}/jans-auth retry=5 connectiontimeout=60 timeout=60
        # Header set Access-Control-Allow-Origin "*"
        Order deny,allow
        Allow from all
    </Location>

    <Location /jans-config-api>
        Header edit Set-Cookie ^((?!opbs|session_state).*)$ $1;HttpOnly
        ProxyPass http://localhost:8074/jans-config-api retry=5 connectiontimeout=60 timeout=60
        Order deny,allow
        Allow from all
    </Location>

    <Location /jans-casa>
        Header edit Set-Cookie ^((?!opbs|session_state).*)$ $1;HttpOnly
        ProxyPass http://localhost:${casa_web_port}/jans-casa retry=5 connectiontimeout=60 timeout=60
        Order deny,allow
        Allow from all 
    </Location>

    <LocationMatch /jans-auth/auth/cert/cert-login.htm>
        SSLVerifyClient optional_no_ca
        SSLVerifyDepth 10
        SSLOptions -StdEnvVars +StrictRequire +ExportCertData

        # Forward certificate to destination server
        RequestHeader set X-ClientCert %{SSL_CLIENT_CERT}s
    </LocationMatch>

    <Location /kc>
     ProxyPass http://localhost:8083/kc retry=5 connectiontimeout=60 timeout=60
     Order deny,allow
     Allow from all
    </Location>

    % if context.get('install_jans_lock') in ('true', True):

    % if context.get('install_jans_lock_as_server') in ('true', True):
    <%
      lock_host_port = jans_lock_port
      lock_host_suffix = 'jans-lock'
    %>
    % else:
    <%
    lock_host_port = jans_auth_port
    lock_host_suffix = 'jans-auth'
    %>
    % endif

    % for lock_grpc_service in ('io.jans.lock.audit.AuditService', 'io.jans.lock.trace.TraceService', 'io.jans.lock.trace.TraceAdminService'):
    <Location /${lock_grpc_service}/>
        # Main proxy configuration
        ProxyPass http://localhost:${lock_host_port}/${lock_host_suffix}/${lock_grpc_service}/ upgrade=h2c
        ProxyPassReverse http://localhost:${lock_host_port}/${lock_host_suffix}/${lock_grpc_service}/

        # Required headers for gRPC
        RequestHeader set Content-Type "application/grpc"

        # Disable buffering and keep-alive for streaming
        SetEnv proxy-nokeepalive 1
        SetEnv proxy-initial-not-pooled 1

        # Disable Request/Response body processing
        SetEnv proxy-sendcl 1

        # Access control
        Require all granted

        # Allow HTTP/2 methods
        Require method GET POST
    </Location>
    % endfor

    % endif

    ProxyPass   /.well-known/openid-configuration http://localhost:${jans_auth_port}/jans-auth/.well-known/openid-configuration
    ProxyPass   /.well-known/webfinger http://localhost:${jans_auth_port}/jans-auth/.well-known/webfinger
    ProxyPass   /.well-known/uma2-configuration http://localhost:${jans_auth_port}/jans-auth/restv1/uma2-configuration
    ProxyPass   /.well-known/fido2-configuration http://localhost:${jans_fido2_port}/jans-fido2/restv1/configuration
    ProxyPass   /.well-known/webauthn http://localhost:${jans_fido2_port}/jans-fido2/restv1/webauthn/configuration
    ProxyPass   /.well-known/authzen-configuration http://localhost:${jans_auth_port}/jans-auth/restv1/authzen-configuration
    ProxyPass   /.well-known/oauth-authorization-server http://localhost:${jans_auth_port}/jans-auth/restv1/oauth-authorization-server
    ProxyPass   /.well-known/scim-configuration http://localhost:8087/jans-scim/restv1/scim-configuration
    ProxyPass   /firebase-messaging-sw.js http://localhost:${jans_auth_port}/jans-auth/firebase-messaging-sw.js
    ProxyPass   /device-code http://localhost:${jans_auth_port}/jans-auth/device_authorization.htm

    % if context.get('install_jans_lock') in ('true', True):
    ProxyPass   /.well-known/lock-server-configuration http://localhost:${lock_host_port}/${lock_host_suffix}/api/v1/configuration
    ProxyPass   /.well-known/govops-trace-configuration http://localhost:${lock_host_port}/${lock_host_suffix}/api/v1/govops-trace-configuration
    <Location /jans-lock>
        Header edit Set-Cookie ^((?!opbs|session_state).*)$ $1;HttpOnly
        ProxyPass http://localhost:${lock_host_port}/${lock_host_suffix} retry=5 connectiontimeout=60 timeout=60
        Order deny,allow
        Allow from all
    </Location>
    % endif

    ProxyErrorOverride On

    <If "%{REQUEST_URI} =~ m#(.*)(/api/v1/|/jans-config-api/|/restv1/token/|/jans-scim/|)(.*)#">
        ProxyErrorOverride Off
    </If>

    ErrorDocument 404 /custom_404.html
    ErrorDocument 500 /custom_500.html
    ErrorDocument 502 /custom_502.html
    ErrorDocument 503 /custom_503.html
    ErrorDocument 504 /custom_504.html
    
</VirtualHost>
