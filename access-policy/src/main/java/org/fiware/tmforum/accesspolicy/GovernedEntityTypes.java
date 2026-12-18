package org.fiware.tmforum.accesspolicy;

import java.util.Set;

/**
 * Every NGSI-LD entity type a production {@link PolicyCarrier} governs, independent of the classpath, so a module
 * without a type's carrier still knows the type is governed. Literal, since the mapped classes are out of this
 * module's reach; {@link GovernedEntityTypesGuard} and an {@code all-in-one} test keep it in step with the carriers.
 */
public final class GovernedEntityTypes {

	public static final Set<String> ALL = Set.of("product-offering", "product-specification", "catalog", "category",
			"service-specification");

	private GovernedEntityTypes() {
	}
}
