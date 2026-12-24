/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.config;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.Logger;

import io.jans.core.cedarling.model.CedarlingConfiguration;
import io.jans.core.cedarling.model.CedarlingPolicyConfiguration;
import io.jans.core.cedarling.model.OpenIDConnectConfig;
import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.config.Conf;
import io.jans.lock.model.config.ErrorMessages;
import io.jans.lock.model.config.StaticConfiguration;
import io.jans.lock.model.error.ErrorResponseFactory;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.model.conf.Configuration;
import io.jans.orm.PersistenceEntryManager;
import io.jans.service.cdi.event.ConfigurationUpdate;
import io.jans.util.properties.FileConfiguration;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;

/**
 * Hot reload of the configuration must drop the cached {@link ErrorResponseFactory} bean together with the other
 * produced configuration beans, so that consumers see the {@code errorReasonEnabled} of the reloaded configuration.
 */
class ConfigurationFactoryReloadTest extends BaseLockServiceTest {

	private ConfigurationFactory factory;

	private Instance<Configuration> configurationInstance;

	private Instance<ErrorResponseFactory> errorResponseFactoryInstance;

	private PersistenceEntryManager entryManager;

	private final List<ErrorResponseFactory> factoryAtDestroy = new ArrayList<>();

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		factory = new ConfigurationFactory();

		FileConfiguration baseConfiguration = mock(FileConfiguration.class);
		when(baseConfiguration.getString("persistence.type")).thenReturn("sql");
		when(baseConfiguration.getString("lock_ConfigurationEntryDN")).thenReturn("ou=configuration,o=jans");

		entryManager = mock(PersistenceEntryManager.class);
		Instance<PersistenceEntryManager> entryManagerInstance = mock(Instance.class);
		when(entryManagerInstance.get()).thenReturn(entryManager);

		configurationInstance = mock(Instance.class);
		Instance<Configuration> selected = mock(Instance.class);
		when(configurationInstance.select(any(Class.class))).thenReturn(selected);
		when(selected.get()).thenReturn(mock(Configuration.class));

		errorResponseFactoryInstance = mock(Instance.class);
		ErrorResponseFactory proxy = mock(ErrorResponseFactory.class);
		when(errorResponseFactoryInstance.get()).thenReturn(proxy);
		org.mockito.Mockito.doAnswer(inv -> {
			factoryAtDestroy.add(factory.getFido2ErrorResponseFactory());
			return null;
		}).when(errorResponseFactoryInstance).destroy(proxy);

		Event<AppConfiguration> updateEvent = mock(Event.class);
		when(updateEvent.select(any(ConfigurationUpdate.Literal.class))).thenReturn(updateEvent);

		setField(factory, "log", mock(Logger.class));
		setField(factory, "baseConfiguration", baseConfiguration);
		setField(factory, "persistenceEntryManagerInstance", entryManagerInstance);
		setField(factory, "configurationInstance", configurationInstance);
		setField(factory, "errorResponseFactoryInstance", errorResponseFactoryInstance);
		setField(factory, "configurationUpdateEvent", updateEvent);
	}

	private Conf conf(long revision, boolean errorReasonEnabled) {
		AppConfiguration dynamic = new AppConfiguration();
		dynamic.setErrorReasonEnabled(errorReasonEnabled);
		Conf conf = new Conf();
		conf.setDynamic(dynamic);
		conf.setStatics(new StaticConfiguration());
		conf.setPolicyConfiguration(new CedarlingPolicyConfiguration());
		conf.setErrors(new ErrorMessages());
		conf.setRevision(revision);
		return conf;
	}

	@Test
	void firstLoad_destroysNothing() {
		when(entryManager.find(eq("ou=configuration,o=jans"), eq(Conf.class), any())).thenReturn(conf(1, false));

		factory.createFromDB(false);

		verify(errorResponseFactoryInstance, never()).destroy(any());
		verify(configurationInstance, never()).destroy(any());
	}

	@Test
	void reload_destroysErrorResponseFactoryAfterTheNewOneIsCreated_andTheOtherFiveStillDestroyed() {
		when(entryManager.find(eq("ou=configuration,o=jans"), eq(Conf.class), any())).thenReturn(conf(1, false));
		factory.createFromDB(false);
		ErrorResponseFactory first = factory.getFido2ErrorResponseFactory();

		when(entryManager.find(eq("ou=configuration,o=jans"), eq(Conf.class), any())).thenReturn(conf(2, true));
		factory.createFromDB(false);

		ErrorResponseFactory second = factory.getFido2ErrorResponseFactory();
		assertNotSame(first, second);
		assertSame(second, factoryAtDestroy.get(0));
		verify(errorResponseFactoryInstance).destroy(errorResponseFactoryInstance.get());

		InOrder order = inOrder(configurationInstance);
		order.verify(configurationInstance).select(OpenIDConnectConfig.class);
		order.verify(configurationInstance).select(CedarlingConfiguration.class);
		order.verify(configurationInstance).select(AppConfiguration.class);
		order.verify(configurationInstance).select(StaticConfiguration.class);
		order.verify(configurationInstance).select(CedarlingPolicyConfiguration.class);
		verify(configurationInstance, org.mockito.Mockito.times(5)).destroy(any());
	}
}
