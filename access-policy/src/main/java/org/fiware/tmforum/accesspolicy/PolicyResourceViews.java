package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Optional;

/**
 * The registry of every {@link PolicyResourceView} bean, looked up per class like {@link PolicyCarriers}; eager, so two
 * views of equal or related types fail the boot.
 */
@Slf4j
@Context
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyResourceViews {

	private static final String RELATED_VIEWS = "Policy resource views %s and %s render related types %s and %s";

	private final ClassValue<Optional<PolicyResourceView<?>>> viewsByType;

	public PolicyResourceViews(List<PolicyResourceView<?>> views, List<PolicyCarrier<?>> carriers) {
		List<PolicyResourceView<?>> registered = List.copyOf(views);
		for (int i = 0; i < registered.size(); i++) {
			for (int j = i + 1; j < registered.size(); j++) {
				requireUnrelated(registered.get(i), registered.get(j));
			}
		}
		this.viewsByType = new ClassValue<>() {
			@Override
			protected Optional<PolicyResourceView<?>> computeValue(Class<?> type) {
				return registered.stream().filter(view -> view.viewedType().isAssignableFrom(type)).findFirst();
			}
		};
		// INFO, not WARN: carriers live in shared models, so most modules carry types they never read by id
		List<String> unviewed = carriers.stream()
				.map(PolicyCarrier::carriedType)
				.filter(type -> find(type).isEmpty())
				.map(Class::getName)
				.toList();
		if (!unviewed.isEmpty()) {
			log.info("Carried types without a policy resource view, a governed read of them is denied: {}", unviewed);
		}
	}

	private static void requireUnrelated(PolicyResourceView<?> first, PolicyResourceView<?> second) {
		Class<?> firstType = first.viewedType();
		Class<?> secondType = second.viewedType();
		if (firstType.isAssignableFrom(secondType) || secondType.isAssignableFrom(firstType)) {
			throw new ConfigurationException(RELATED_VIEWS.formatted(first.getClass().getName(),
					second.getClass().getName(), firstType.getName(), secondType.getName()));
		}
	}

	/** The view rendering {@code type} or one of its supertypes. */
	public Optional<PolicyResourceView<?>> find(Class<?> type) {
		return viewsByType.get(type);
	}
}
