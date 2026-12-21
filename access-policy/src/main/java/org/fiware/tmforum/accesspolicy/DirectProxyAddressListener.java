package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.http.client.ServiceHttpClientConfiguration;
import jakarta.inject.Singleton;

import java.net.Proxy;

/**
 * Lets {@code micronaut.http.services.<id>.proxy-type: direct} opt any named client out of a default-client proxy.
 * A service copies the default {@code proxy-address}, and Micronaut then builds a DIRECT proxy with an address, which
 * {@link Proxy} rejects on every request; the inherited address is dropped instead.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class DirectProxyAddressListener implements BeanCreatedEventListener<ServiceHttpClientConfiguration> {

	@Override
	public ServiceHttpClientConfiguration onCreated(BeanCreatedEvent<ServiceHttpClientConfiguration> event) {
		ServiceHttpClientConfiguration configuration = event.getBean();
		if (configuration.getProxyType() == Proxy.Type.DIRECT) {
			configuration.setProxyAddress(null);
		}
		return configuration;
	}
}
