/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.configapi.plugin.metric.rest;

import static org.testng.Assert.assertTrue;

import io.jans.configapi.exception.GlobalErrorHandler;

import java.util.Set;

import org.testng.annotations.Test;

import jakarta.ws.rs.ext.ExceptionMapper;

/**
 * Unit test (no server needed) of the JAX-RS classes registered by the metric plugin.
 */
public class ApiApplicationTest {

    @Test
    public void registersGlobalErrorHandler() {
        Set<Class<?>> classes = new ApiApplication().getClasses();
        assertTrue(classes.contains(GlobalErrorHandler.class));
        assertTrue(ExceptionMapper.class.isAssignableFrom(GlobalErrorHandler.class));
    }

    @Test
    public void stillRegistersResources() {
        Set<Class<?>> classes = new ApiApplication().getClasses();
        assertTrue(classes.contains(MetricResource.class));
        assertTrue(classes.contains(MetricAggregationResource.class));
    }
}
