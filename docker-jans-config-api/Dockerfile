# =================================
# Main Image
# =================================
# glibc zlib for the glibc JDK, which otherwise loads Alpine's musl libz (crashes on arm64)
FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e AS glibc-zlib
# hadolint ignore=DL3008,DL3009
RUN apt-get update \
    && apt-get install -y --no-install-recommends --only-upgrade zlib1g \
    && cp -L "/usr/lib/$(uname -m)-linux-gnu/libz.so.1" /libz.so.1

FROM bellsoft/liberica-openjre-alpine:17.0.21@sha256:804f98b28c12668e57825acd09d591879a9f79b9297d67f594965467a956b191

COPY --from=glibc-zlib /libz.so.1 /usr/lib/jvm/jre/lib/libz.so.1

# ===============
# Alpine packages
# ===============

RUN apk update \
    && apk upgrade --available \
    && apk add --no-cache openssl python3 tini curl py3-psycopg2 \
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
    && java -jar /tmp/jython-installer.jar -v -s -d /opt/jython -e ensurepip \
    && rm -f /tmp/jython-installer.jar /tmp/*.properties

# ==========
# Config API
# ==========

ENV CN_VERSION=0.0.0-nightly
ENV CN_RELEASE_TAG=nightly
ENV CN_BUILD_DATE='2026-10-06T16:25:49Z'

# Base URL for the released WAR + plugin jars; overridable (e.g. CI serving locally-built artifacts)
# so the image build need not depend on the GitHub release being populated.
ARG CN_RELEASE_DOWNLOAD_URL=https://github.com/JanssenProject/jans/releases/download/${CN_RELEASE_TAG}
ENV CN_SOURCE_URL=${CN_RELEASE_DOWNLOAD_URL}/jans-config-api-server-${CN_VERSION}.war

# Install Jans Config API
RUN mkdir -p ${JETTY_BASE}/jans-config-api/webapps \
    && wget -nv ${CN_SOURCE_URL} -O ${JETTY_BASE}/jans-config-api/webapps/jans-config-api.war \
    && java -jar ${JETTY_HOME}/start.jar jetty.home=${JETTY_HOME} jetty.base=${JETTY_BASE}/jans-config-api --add-modules=server,resources,http,forwarded,ee9-deploy,ee9-websocket-jakarta,ee9-cdi-decorate,jmx,logging-log4j2 --approve-all-licenses

# =======
# Plugins
# =======

# @TODO: add shibboleth as plugin when artifact is ready
RUN set -e \
    && mkdir -p ${JETTY_BASE}/jans-config-api/_plugins \
    && for plugin in scim admin-ui fido2 user-mgt lock jans-link metric; \
    do \
        wget -nv "${CN_RELEASE_DOWNLOAD_URL}/${plugin}-plugin-${CN_VERSION}-distribution.jar" -O "${JETTY_BASE}/jans-config-api/_plugins/${plugin}-plugin.jar" || exit 1; \
    done

# agama projects required by plugins
RUN mkdir -p /usr/share/java \
    && wget -nv "${CN_RELEASE_DOWNLOAD_URL}/admin-ui-plugin-${CN_VERSION}-agama-pw.gama" -O "/usr/share/java/admin-ui-plugin-agama-pw.gama"

# ===========
# Assets sync
# ===========

RUN mkdir -p /etc/jans/conf \
    /app/static/rdbm \
    /app/schema \
    /app/templates/jans-config-api \
    /opt/jans/bin

ARG JANS_SOURCE_VERSION=59cf1466eb4bff14ce6018a9e99847095fcd052d
ENV JANS_SOURCE_VERSION=${JANS_SOURCE_VERSION}
ARG JANS_SETUP_DIR=jans-linux-setup/jans_setup
ARG JANS_CONFIG_API_RESOURCES=jans-config-api/server/src/main/resources

# note that as we're pulling from a monorepo (with multiple project in it)
# we are using partial-clone and sparse-checkout to get the assets
ARG GIT_CLONE_DEPTH=100
WORKDIR /tmp/jans

RUN git clone --depth ${GIT_CLONE_DEPTH} --filter blob:none --no-checkout https://github.com/janssenproject/jans . \
    && git sparse-checkout init --cone \
    && git sparse-checkout add ${JANS_SETUP_DIR} \
    && git sparse-checkout add ${JANS_CONFIG_API_RESOURCES} \
    && git sparse-checkout add jans-pycloudlib \
    && git checkout ${JANS_SOURCE_VERSION} \
    && cp ${JANS_SETUP_DIR}/static/rdbm/sql_data_types.json /app/static/rdbm/ \
    && cp ${JANS_SETUP_DIR}/static/rdbm/ldap_sql_data_type_mapping.json /app/static/rdbm/ \
    && cp ${JANS_SETUP_DIR}/static/rdbm/opendj_attributes_syntax.json /app/static/rdbm/ \
    && cp ${JANS_SETUP_DIR}/schema/jans_schema.json /app/schema/ \
    && cp ${JANS_SETUP_DIR}/schema/custom_schema.json /app/schema/ \
    && cp ${JANS_SETUP_DIR}/schema/opendj_types.json /app/schema/ \
    && cp ${JANS_SETUP_DIR}/templates/jans-config-api/config.ldif /app/templates/jans-config-api/ \
    && cp ${JANS_SETUP_DIR}/templates/jans-config-api/dynamic-conf.json /app/templates/jans-config-api/ \
    && cp ${JANS_SETUP_DIR}/setup_app/utils/printVersion.py /opt/jans/bin/printVersion.py \
    && cp ${JANS_SETUP_DIR}/templates/*.properties /app/templates/ \
    && chmod +x /opt/jans/bin/printVersion.py \
    && ln -s /opt/jans/bin/printVersion.py /opt/jans/bin/show_version.py \
    && cp ${JANS_CONFIG_API_RESOURCES}/config-api-rs-protect.json /app/templates/jans-config-api/ \
    && mkdir -p org/eclipse/jetty \
    && cp ${JANS_SETUP_DIR}/static/favicon.ico org/eclipse/jetty/favicon.ico \
    && zip -r ${JETTY_HOME}/lib/jetty-server-${JETTY_VERSION}.jar org/eclipse/jetty/favicon.ico \
    && cp ${JANS_SETUP_DIR}/static/scripts/facter /usr/bin/facter \
    && chmod +x /usr/bin/facter \
    && cp ${JANS_SETUP_DIR}/static/scripts/get_agama_lab_projects.py /opt/jans/bin/get_agama_lab_projects.py \
    && chmod +x /opt/jans/bin/get_agama_lab_projects.py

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
    CN_CONFIG_API_JAVA_OPTIONS="" \
    GOOGLE_PROJECT_ID="" \
    CN_GOOGLE_SECRET_VERSION_ID=latest \
    CN_GOOGLE_SECRET_NAME_PREFIX=jans \
    CN_PROMETHEUS_PORT="" \
    CN_AWS_SECRETS_ENDPOINT_URL="" \
    CN_AWS_SECRETS_PREFIX=jans \
    CN_AWS_SECRETS_REPLICA_FILE="" \
    CN_CONFIG_API_CREATE_SCOPES=true \
    CN_CONFIG_API_JETTY_PORT=8074 \
    CN_CONFIG_API_JETTY_HOST=0.0.0.0 \
    CN_JETTY_ARGS="" \
    CN_SSL_CERT_FROM_SECRETS=true

# ==========
# misc stuff
# ==========

EXPOSE $CN_CONFIG_API_JETTY_PORT

LABEL org.opencontainers.image.url="ghcr.io/janssenproject/jans/config-api" \
    org.opencontainers.image.authors="Janssen Project <support@jans.io>" \
    org.opencontainers.image.vendor="Janssen Project" \
    org.opencontainers.image.version="0.0.0-nightly" \
    org.opencontainers.image.title="Janssen Config API" \
    org.opencontainers.image.description=""

# ===========
# Custom libs
# ===========

RUN mkdir -p /etc/certs \
    ${JETTY_BASE}/jans-config-api/logs \
    ${JETTY_BASE}/jans-config-api/custom/libs \
    ${JETTY_BASE}/jans-config-api/etc/jetty/security \
    ${JETTY_BASE}/jans-config-api/custom/config \
    ${JETTY_BASE}/common/libs \
    ${JETTY_HOME}/temp \
    /usr/share/java \
    /var/log/adminui

RUN touch /etc/hosts.back
COPY templates /app/templates/
RUN cp /app/templates/jans-config-api/jans-config-api.xml ${JETTY_BASE}/jans-config-api/webapps/
COPY scripts /app/scripts
RUN chmod +x /app/scripts/entrypoint.sh

# drop-replacement for jans-linux-setup jans_services_status.py script
COPY contrib/external_healthcheck.py /opt/jans/bin/jans_services_status.py
RUN chmod +x /opt/jans/bin/jans_services_status.py

# unquote apiApprovedIssuer
RUN sed -i 's/"${apiApprovedIssuer}"/${apiApprovedIssuer}/g' /app/templates/jans-config-api/dynamic-conf.json

RUN sed -i 's/\(<New id="DefaultHandler" class="org.eclipse.jetty.server.handler.DefaultHandler"\)\/\(>\)/\1\2<Set name="showContexts">false<\/Set><\/New>/' /opt/jetty/etc/jetty.xml

RUN sed -i 's/\${sys:log.base}\/logs/\/var\/log\/adminui/g' /app/templates/jans-config-api/log4j2-adminui.xml

RUN ln -sf /usr/lib/jvm/jre /opt/java

# extra java.security (activated when admin-ui plugin is enabled)
COPY contrib/java.security ${JETTY_BASE}/jans-config-api/etc/jetty/security/java.security

# create non-root user
RUN adduser -s /bin/sh -h /home/1000 -D -G root -u 1000 jetty

# adjust ownership and permission
RUN chmod -R g=u ${JETTY_BASE}/jans-config-api/custom/config \
    && chown -R 1000:0 ${JETTY_BASE}/jans-config-api/custom/config \
    && chmod 664 ${JETTY_BASE}/jans-config-api/resources/log4j2.xml \
    && chmod -R g=u ${JETTY_BASE}/jans-config-api/logs \
    && chmod -R g=u /etc/certs \
    && chmod -R g=u /etc/jans \
    && chmod 664 /etc/hosts.back \
    && chmod 664 /opt/java/lib/security/cacerts \
    && chmod -R g=u /app/templates/jans-config-api \
    && chmod -R g=u ${JETTY_BASE}/jans-config-api/etc \
    && chown -R 1000:0 ${JETTY_BASE}/common/libs \
    && chown -R 1000:0 ${JETTY_BASE}/jans-config-api/custom/libs \
    && chmod -R g=u ${JETTY_BASE}/jans-config-api/custom/libs \
    && chown -R 1000:0 /usr/share/java \
    && chown -R 1000:0 /opt/prometheus \
    && chown -R 1000:0 ${JETTY_BASE}/jans-config-api/_plugins \
    && chown -R 1000:0 ${JETTY_BASE}/jans-config-api/etc \
    && chown 1000:0 ${JETTY_BASE}/jans-config-api/webapps/jans-config-api.xml \
    && chown -R 1000:0 ${JETTY_HOME}/temp \
    && chown -R 1000:0 /var/log/adminui

USER 1000

RUN mkdir -p $HOME/.config/gcloud

ENTRYPOINT ["tini", "-e", "143", "-g", "--"]
CMD ["sh", "/app/scripts/entrypoint.sh"]
