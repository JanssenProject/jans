# =================================
# Main Image
# =================================
# glibc zlib for the glibc JDK, which otherwise loads Alpine's musl libz (crashes on arm64)
FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e AS glibc-zlib
# hadolint ignore=DL3008,DL3009
RUN apt-get update \
    && apt-get install -y --no-install-recommends --only-upgrade zlib1g \
    && cp -L "/usr/lib/$(uname -m)-linux-gnu/libz.so.1" /libz.so.1

FROM bellsoft/liberica-openjdk-alpine:17.0.21@sha256:d2a7df63eacdba722b47e628cafb3b433c4a2f7369d73db6f3925fa8b2b49d03

COPY --from=glibc-zlib /libz.so.1 /usr/lib/jvm/jdk/lib/libz.so.1

# ===============
# Alpine packages
# ===============

RUN apk update \
    && apk upgrade --available \
    && apk add --no-cache openssl python3 tini curl bash py3-psycopg2 \
    && apk add --no-cache --virtual .build-deps wget git zip

# =====
# Jetty
# =====

ARG JETTY_VERSION=12.1.14
ARG JETTY_HOME=/opt/jetty
ARG JETTY_BASE=/opt/jans/jetty
ARG JETTY_USER_HOME_LIB=/home/jetty/lib

# Install jetty
RUN wget -nv https://repo1.maven.org/maven2/org/eclipse/jetty/jetty-home/${JETTY_VERSION}/jetty-home-${JETTY_VERSION}.tar.gz -O /tmp/jetty.tar.gz \
    && mkdir -p /opt \
    && tar -xzf /tmp/jetty.tar.gz -C /opt \
    && mv /opt/jetty-home-${JETTY_VERSION} ${JETTY_HOME} \
    && rm -rf /tmp/jetty.tar.gz

# ======
# Jython
# ======

ARG JYTHON_VERSION=2.7.4
ARG JYTHON_BUILD_DATE='2025-10-17 18:14'
RUN wget -nv https://repo1.maven.org/maven2/org/python/jython-installer/${JYTHON_VERSION}/jython-installer-${JYTHON_VERSION}.jar -O /tmp/jython-installer.jar \
    && mkdir -p /opt/jython \
    && java -jar /tmp/jython-installer.jar -v -s -d /opt/jython \
    && rm -f /tmp/jython-installer.jar /tmp/*.properties

# install pydev debugger into Jython
RUN wget -nv https://github.com/fabioz/PyDev.Debugger/archive/refs/tags/pydev_debugger_2_3_0.tar.gz -P /tmp \
    && tar xvf /tmp/pydev_debugger_2_3_0.tar.gz -C /tmp \
    && cd /tmp/PyDev.Debugger-pydev_debugger_2_3_0 \
    && /opt/jython/bin/pip install . \
    && rm -rf /tmp/pydev_debugger* /tmp/PyDev.Debugger-*

# uninstall modules included in Jython ensurepip to reduce vulnerabilities
RUN /opt/jython/bin/pip uninstall -y pip setuptools

# ===========
# Auth server
# ===========

ENV CN_VERSION=0.0.0-nightly
ENV CN_RELEASE_TAG=nightly
ENV CN_BUILD_DATE='2026-10-06T16:25:49Z'

# Override CN_RELEASE_DOWNLOAD_URL at build time to install a locally-built WAR (e.g. the AIO
# integration CI serves the PR-built artifacts) instead of the published release.
ARG CN_RELEASE_DOWNLOAD_URL=https://github.com/JanssenProject/jans/releases/download/${CN_RELEASE_TAG}
ENV CN_SOURCE_URL=${CN_RELEASE_DOWNLOAD_URL}/jans-auth-server-${CN_VERSION}.war

# Install Jans Auth
RUN mkdir -p ${JETTY_BASE}/jans-auth/webapps \
    && wget -nv ${CN_SOURCE_URL} -O ${JETTY_BASE}/jans-auth/webapps/jans-auth.war

RUN java -jar ${JETTY_HOME}/start.jar jetty.home=${JETTY_HOME} jetty.base=${JETTY_BASE}/jans-auth --add-modules=server,resources,http,forwarded,threadpool,ee9-deploy,ee9-annotations,ee9-websocket-jakarta,ee9-cdi-decorate,jmx,logging-log4j2,http2c --approve-all-licenses

# ===========
# Custom libs
# ===========

RUN mkdir -p /usr/share/java \
    ${JETTY_BASE}/jans-auth/_libs \
    ${JETTY_BASE}/jans-auth/_lock_libs \
    ${JETTY_BASE}/jans-auth/custom/libs

ARG TWILIO_VERSION=11.3.6
ARG JSMPP_VERSION=2.3.7

# Download other custom libs directly to custom/libs (always available)
# Using set -e to ensure any failed wget aborts the build
RUN set -e \
    && wget -nv https://repo1.maven.org/maven2/com/twilio/sdk/twilio/${TWILIO_VERSION}/twilio-${TWILIO_VERSION}.jar -P ${JETTY_BASE}/jans-auth/custom/libs/ \
    && wget -nv https://repo1.maven.org/maven2/org/jsmpp/jsmpp/${JSMPP_VERSION}/jsmpp-${JSMPP_VERSION}.jar -P ${JETTY_BASE}/jans-auth/custom/libs/ \
    && for custom_lib in casa-config jans-fido2-client jans-fido2-model agama-inbound; \
    do \
        wget -nv "https://github.com/JanssenProject/jans/releases/download/${CN_RELEASE_TAG}/${custom_lib}-${CN_VERSION}.jar" -P "${JETTY_BASE}/jans-auth/custom/libs" || exit 1; \
    done

# Download jans-lock JARs to _lock_libs (conditionally copied via Python script when lock is enabled)
RUN wget -nv ${CN_RELEASE_DOWNLOAD_URL}/jans-lock-server-${CN_VERSION}-service-deps-pack.zip -O /tmp/lock-svc-deps.zip \
    && unzip -q /tmp/lock-svc-deps.zip -d ${JETTY_BASE}/jans-auth/_lock_libs \
    && rm -f /tmp/lock-svc-deps.zip

# ===========
# Assets sync
# ===========

RUN mkdir -p ${JETTY_BASE}/jans-auth/agama/fl \
    ${JETTY_BASE}/jans-auth/agama/ftl \
    ${JETTY_BASE}/jans-auth/agama/scripts \
    /app/templates \
    /app/static/rdbm \
    /app/schema

ARG JANS_SOURCE_VERSION=1232d667f44e2a71c1c1d4afc146fd956edeb25a
ENV JANS_SOURCE_VERSION=${JANS_SOURCE_VERSION}
ARG JANS_SETUP_DIR=jans-linux-setup/jans_setup

# note that as we're pulling from a monorepo (with multiple project in it)
# we are using partial-clone and sparse-checkout to get the assets
ARG GIT_CLONE_DEPTH=100
WORKDIR /tmp/jans

RUN git clone --depth ${GIT_CLONE_DEPTH} --filter blob:none --no-checkout https://github.com/janssenproject/jans . \
    && git sparse-checkout init --cone \
    && git sparse-checkout add agama/misc \
    && git sparse-checkout add jans-linux-setup/jans_setup \
    && git sparse-checkout add jans-pycloudlib \
    && git sparse-checkout add jans-config-api/plugins/docs \
    && git sparse-checkout add jans-lock/lock-server/service/src/main/policy_store \
    && git sparse-checkout add jans-cedarling/schema \
    && git checkout ${JANS_SOURCE_VERSION} \
    && cp ${JANS_SETUP_DIR}/static/rdbm/sql_data_types.json /app/static/rdbm/ \
    && cp ${JANS_SETUP_DIR}/static/rdbm/ldap_sql_data_type_mapping.json /app/static/rdbm/ \
    && cp ${JANS_SETUP_DIR}/static/rdbm/opendj_attributes_syntax.json /app/static/rdbm/ \
    && cp ${JANS_SETUP_DIR}/schema/jans_schema.json /app/schema/ \
    && cp ${JANS_SETUP_DIR}/schema/custom_schema.json /app/schema/ \
    && cp ${JANS_SETUP_DIR}/schema/opendj_types.json /app/schema/ \
    && cp ${JANS_SETUP_DIR}/templates/*.properties /app/templates/ \
    && cp -R agama/misc/* ${JETTY_BASE}/jans-auth/agama/ \
    && cp -R ${JANS_SETUP_DIR}/static/auth/conf /etc/certs \
    && mkdir -p /opt/jans/python/libs \
    && cp -R ${JANS_SETUP_DIR}/templates/jans-lock /app/templates/ \
    && mkdir -p org/eclipse/jetty \
    && cp ${JANS_SETUP_DIR}/static/favicon.ico org/eclipse/jetty/favicon.ico \
    && zip -r ${JETTY_HOME}/lib/jetty-server-${JETTY_VERSION}.jar org/eclipse/jetty/favicon.ico \
    && cp jans-config-api/plugins/docs/lock-plugin-swagger.yaml /app/templates/jans-lock/ \
    && cp -R jans-lock/lock-server/service/src/main/policy_store /app/templates/jans-lock/policy_store \
    && cp jans-cedarling/schema/cedarling_core.json /app/templates/jans-lock/cedarling_core.json

WORKDIR /

# ======
# Python
# ======

# default pip timeout
ARG PIP_TIMEOUT=15
COPY requirements.txt /app/requirements.txt
RUN EXT_MANAGED_FILE=$(python3 -c "import sysconfig; print(sysconfig.get_path('stdlib') + '/EXTERNALLY-MANAGED')") \
    && mv "${EXT_MANAGED_FILE}" "${EXT_MANAGED_FILE}.disabled" \
    && python3 -m ensurepip \
    && pip3 install --no-cache-dir -U pip wheel setuptools --timeout ${PIP_TIMEOUT} \
    && pip3 install --no-cache-dir -r /app/requirements.txt --timeout ${PIP_TIMEOUT} \
    && pip3 install --no-cache-dir -U --force-reinstall 'kubernetes!=36.*' --timeout ${PIP_TIMEOUT} \
    && pip3 uninstall -y pip wheel

# ==========
# Prometheus
# ==========

WORKDIR /opt/prometheus

ENV PROMETHEUS_AGENT_VERSION=1.5.0
COPY static/prometheus-config.yaml /opt/prometheus/
RUN wget -nv --tries=5 --retry-connrefused --retry-on-http-error=429,500,502,503,504 --waitretry=15 -T 30 https://github.com/prometheus/jmx_exporter/releases/download/$PROMETHEUS_AGENT_VERSION/jmx_prometheus_javaagent-$PROMETHEUS_AGENT_VERSION.jar \
    && wget -nv --tries=5 --retry-connrefused --retry-on-http-error=429,500,502,503,504 --waitretry=15 -T 30 https://github.com/prometheus/jmx_exporter/releases/download/$PROMETHEUS_AGENT_VERSION/jmx_prometheus_javaagent-$PROMETHEUS_AGENT_VERSION.jar.sha256 \
    && sha256sum -c jmx_prometheus_javaagent-$PROMETHEUS_AGENT_VERSION.jar.sha256

WORKDIR /

# =======
# Cleanup
# =======

RUN apk del .build-deps \
    && rm -rf /var/cache/apk/* /tmp/jans

# =======
# License
# =======

COPY LICENSE /licenses/LICENSE

# ==========
# Config ENV
# ==========

ENV CN_CONFIG_ADAPTER=consul \
    CN_CONFIG_CONSUL_HOST=localhost \
    CN_CONFIG_CONSUL_PORT=8500 \
    CN_CONFIG_CONSUL_CONSISTENCY=stale \
    CN_CONFIG_CONSUL_SCHEME=http \
    CN_CONFIG_CONSUL_VERIFY=true \
    CN_CONFIG_CONSUL_CACERT_FILE=/etc/certs/consul_ca.crt \
    CN_CONFIG_CONSUL_CERT_FILE=/etc/certs/consul_client.crt \
    CN_CONFIG_CONSUL_KEY_FILE=/etc/certs/consul_client.key \
    CN_CONFIG_CONSUL_TOKEN_FILE=/etc/certs/consul_token \
    CN_CONFIG_CONSUL_NAMESPACE=jans \
    CN_CONFIG_KUBERNETES_NAMESPACE=default \
    CN_CONFIG_KUBERNETES_CONFIGMAP=jans \
    CN_CONFIG_KUBERNETES_USE_KUBE_CONFIG=false

# ==========
# Secret ENV
# ==========

ENV CN_SECRET_ADAPTER=vault \
    CN_SECRET_VAULT_VERIFY=false \
    CN_SECRET_VAULT_ROLE_ID_FILE=/etc/certs/vault_role_id \
    CN_SECRET_VAULT_SECRET_ID_FILE=/etc/certs/vault_secret_id \
    CN_SECRET_VAULT_CERT_FILE=/etc/certs/vault_client.crt \
    CN_SECRET_VAULT_KEY_FILE=/etc/certs/vault_client.key \
    CN_SECRET_VAULT_CACERT_FILE=/etc/certs/vault_ca.crt \
    CN_SECRET_VAULT_NAMESPACE="" \
    CN_SECRET_VAULT_ADDR=http://localhost:8200 \
    CN_SECRET_VAULT_KV_PATH=secret \
    CN_SECRET_VAULT_PREFIX=jans \
    CN_SECRET_VAULT_APPROLE_PATH=approle \
    CN_SECRET_KUBERNETES_NAMESPACE=default \
    CN_SECRET_KUBERNETES_SECRET=jans \
    CN_SECRET_KUBERNETES_USE_KUBE_CONFIG=false

# ===============
# Persistence ENV
# ===============

ENV CN_PERSISTENCE_TYPE=sql \
    CN_HYBRID_MAPPING="{}"

# ===========
# Generic ENV
# ===========

ENV CN_MAX_RAM_PERCENTAGE=75.0 \
    CN_WAIT_MAX_TIME=300 \
    CN_WAIT_SLEEP_DURATION=10 \
    PYTHON_HOME=/opt/jython \
    CN_DOCUMENT_STORE_TYPE=DB \
    CN_AUTH_JAVA_OPTIONS="" \
    CN_SYNC_JKS_ENABLED=false \
    CN_SYNC_JKS_INTERVAL=30 \
    GOOGLE_PROJECT_ID="" \
    CN_GOOGLE_SECRET_VERSION_ID=latest \
    CN_GOOGLE_SECRET_NAME_PREFIX=jans \
    CN_JETTY_REQUEST_HEADER_SIZE=8192 \
    CN_JETTY_ARGS="" \
    CN_PROMETHEUS_PORT="" \
    CN_AWS_SECRETS_ENDPOINT_URL="" \
    CN_AWS_SECRETS_PREFIX=jans \
    CN_AWS_SECRETS_REPLICA_FILE="" \
    CN_AUTH_JETTY_PORT=8080 \
    CN_AUTH_JETTY_HOST=0.0.0.0 \
    CN_SHARE_AUTH_CONF=true \
    CN_LOCK_ENABLED=false \
    CN_SSL_CERT_FROM_SECRETS=true

# @TODO: revisit the usage (if any)
ENV ADMIN_UI_JWKS=http://${CN_AUTH_JETTY_HOST}:${CN_AUTH_JETTY_PORT}/jans-auth/restv1/jwks

# ==========
# misc stuff
# ==========

EXPOSE $CN_AUTH_JETTY_PORT

LABEL org.opencontainers.image.url="ghcr.io/janssenproject/jans/auth-server" \
    org.opencontainers.image.authors="Janssen Project <support@jans.io>" \
    org.opencontainers.image.vendor="Janssen Project" \
    org.opencontainers.image.version="0.0.0-nightly" \
    org.opencontainers.image.title="Janssen Authorization Server" \
    org.opencontainers.image.description="OAuth 2.0 server and client; OpenID Connect Provider (OP) & UMA Authorization Server (AS)"

RUN mkdir -p ${JETTY_BASE}/jans-auth/custom/pages \
    ${JETTY_BASE}/jans-auth/custom/static \
    ${JETTY_BASE}/jans-auth/custom/libs \
    ${JETTY_BASE}/jans-auth/custom/i18n \
    ${JETTY_BASE}/jans-auth/logs \
    ${JETTY_BASE}/common/libs \
    ${JETTY_HOME}/temp \
    /etc/jans/conf \
    /app/templates \
    /etc/certs

COPY templates /app/templates/
RUN cp /app/templates/jans-auth/jans-auth.xml ${JETTY_BASE}/jans-auth/webapps/ \
    && cp /app/templates/jans-auth/jans-auth_web_resources.xml ${JETTY_BASE}/jans-auth/webapps/ \
    && cp /app/templates/jans-auth/agama_web_resources.xml ${JETTY_BASE}/jans-auth/webapps/
COPY scripts /app/scripts
RUN chmod +x /app/scripts/entrypoint.sh

RUN sed -i 's/\(<New id="DefaultHandler" class="org.eclipse.jetty.server.handler.DefaultHandler"\)\/\(>\)/\1\2<Set name="showContexts">false<\/Set><\/New>/' /opt/jetty/etc/jetty.xml

RUN ln -sf /usr/lib/jvm/jdk /opt/java

# create non-root user
RUN adduser -s /bin/sh -h /home/1000 -D -G root -u 1000 jetty

# adjust ownership and permission
RUN chmod -R g=u ${JETTY_BASE}/jans-auth/custom \
    && chmod 664 ${JETTY_BASE}/jans-auth/resources/log4j2.xml \
    && chmod -R g=u ${JETTY_BASE}/jans-auth/logs \
    && chmod -R g=u /etc/certs \
    && chmod -R g=u /etc/jans \
    && chmod 664 /opt/java/lib/security/cacerts \
    && chown -R 1000:0 ${JETTY_BASE}/jans-auth/agama \
    && chown -R 1000:0 ${JETTY_BASE}/jans-auth/custom \
    && chown -R 1000:0 ${JETTY_BASE}/jans-auth/resources \
    && chown -R 1000:0 /opt/jans/python/libs \
    && chown -R 1000:0 ${JETTY_BASE}/common/libs \
    && chown -R 1000:0 ${JETTY_BASE}/jans-auth/custom/libs \
    && chmod -R g=u ${JETTY_BASE}/jans-auth/custom/libs \
    && chown -R 1000:0 /usr/share/java \
    && chown -R 1000:0 /opt/prometheus \
    && chown 1000:0 ${JETTY_BASE}/jans-auth/webapps/jans-auth.xml \
    && chown -R 1000:0 ${JETTY_HOME}/temp \
    && chown -R 1000:0 ${JETTY_BASE}/jans-auth/_libs \
    && chown -R 1000:0 ${JETTY_BASE}/jans-auth/_lock_libs \
    && chown -R 1000:0 /app/templates

USER 1000

RUN mkdir -p $HOME/.config/gcloud

ENTRYPOINT ["tini", "-e", "143", "-g", "--"]
CMD ["sh", "/app/scripts/entrypoint.sh"]
